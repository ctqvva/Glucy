package tk.glucodata.data.journal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.AtomicFile
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tk.glucodata.data.food.FoodAmount
import tk.glucodata.data.food.FoodItem
import tk.glucodata.data.food.FoodMath
import tk.glucodata.data.food.FoodPortion
import tk.glucodata.data.food.FoodPortionKind
import tk.glucodata.data.food.FoodSource

enum class PhotoLifetime(val days: Int) { NONE(0), MONTH(30), QUARTER(90), KEEP(-1) }

/** Transient editor payload. Never part of a Room entity, backup, or outbound treatment. */
class MealAttachment(val bitmap: Bitmap, val lifetime: PhotoLifetime, val savedAt: Long = 0L, val fingerprint: String? = null)

internal data class LocalMeal(
    val items: List<JournalFoodUse>,
    val photo: MealAttachment? = null,
    val fingerprint: String? = null,
)

private fun JSONObject.number(key: String) = if (isNull(key)) null else getDouble(key).toFloat().also {
    require(it.isFinite() && it >= 0f)
}

private fun JournalFoodUse.encode(): JSONObject = with(food) {
    JSONObject().put("key", key).put("source", source.name).put("name", name).put("brand", brand)
        .put("basis", referenceGrams).put("carbs", carbs).put("protein", protein).put("fat", fat)
        .put("fiber", fiber).put("kcal", kcal).put("liquid", isLiquid).put("duration", absorptionMinutes)
        .put("id", libraryId).put("barcode", barcode).put("alias", alias)
        .put("quantity", amount.quantity).put("unit", amount.portionIndex)
        .put("portions", JSONArray(portions.map {
            JSONObject().put("kind", it.kind.name).put("grams", it.grams).put("label", it.label)
        }))
}

private fun JSONObject.decodeItem(): JournalFoodUse {
    val portions = getJSONArray("portions")
    val food = FoodItem(
        getString("key"), FoodSource.valueOf(getString("source")), getString("name"),
        optString("brand").ifBlank { null }, number("basis"), requireNotNull(number("carbs")),
        number("protein"), number("fat"), number("fiber"), number("kcal"),
        List(portions.length()) { index ->
            val p = portions.getJSONObject(index)
            FoodPortion(FoodPortionKind.valueOf(p.getString("kind")), requireNotNull(p.number("grams")),
                p.optString("label").ifBlank { null })
        }, getBoolean("liquid"), optInt("duration").takeIf { it > 0 },
        optLong("id").takeIf { it > 0 }, optString("barcode").ifBlank { null }
    )
    val amount = FoodAmount(requireNotNull(number("quantity")), getInt("unit"))
    require(amount.quantity > 0 && amount.portionIndex in -1 until food.portions.size)
    return JournalFoodUse(food, amount, optString("alias"))
}

internal fun List<JournalFoodUse>.matchesCarbs(amount: Float?): Boolean {
    if (isEmpty() || amount == null) return false
    val sum = sumOf { FoodMath.nutrients(it.food, it.amount).carbs.toDouble() }.toFloat()
    return sum.isFinite() && kotlin.math.abs(sum - amount) <= 0.05001f
}

// Only the phone that saved a meal owns this file. Keep the optional image after the
// length-prefixed recipe so finding recent meals never decodes (or reads) any pixels.
internal class LocalMeals(context: Context) {
    private val directory by lazy { File(context.noBackupFilesDir, "journal-meals") }
    private fun file(id: Long) = AtomicFile(File(directory, "$id.meal"))

    companion object {
        private val lock = Mutex()
        private const val DAY = 86_400_000L
        private const val MAX_HEADER = 512 * 1024
    }

    private fun identity(row: JournalEntryEntity) = JSONArray(listOf(row.recoveryId, row.createdAt,
        row.timestamp, row.entryType, row.source, row.title, row.amount)).toString()

    private fun encode(row: JournalEntryEntity, meal: LocalMeal, now: Long) {
        val photo = meal.photo?.takeIf { it.lifetime != PhotoLifetime.NONE }
        if (meal.items.isEmpty() && photo == null) return file(row.id).delete()
        val header = JSONObject().put("owner", identity(row))
            .put("foods", JSONArray(meal.items.map { it.encode() }))
            .put("lifetime", (photo?.lifetime ?: PhotoLifetime.NONE).name)
            .put("imageKey", photo?.fingerprint?.takeIf { meal.items.size == 1 })
            .put("at", photo?.savedAt?.takeIf { it > 0 } ?: now)
        write(row.id, header, photo?.bitmap)
    }

    @Suppress("DEPRECATION")
    private fun write(id: Long, header: JSONObject, image: Bitmap?) {
        val bytes = header.toString().toByteArray()
        require(bytes.size <= MAX_HEADER)
        directory.mkdirs()
        val target = file(id)
        val out = target.startWrite()
        try {
            DataOutputStream(out).apply { writeInt(bytes.size); write(bytes) }
            if (image != null) {
                val scale = minOf(1f, 640f / maxOf(image.width, image.height))
                val small = Bitmap.createScaledBitmap(image, (image.width * scale).toInt().coerceAtLeast(1),
                    (image.height * scale).toInt().coerceAtLeast(1), true)
                check(small.compress(Bitmap.CompressFormat.WEBP, 78, out))
            }
            target.finishWrite(out)
        } catch (failure: Throwable) {
            target.failWrite(out)
            throw failure
        }
    }

    private fun read(row: JournalEntryEntity, pixels: Boolean, now: Long): LocalMeal? {
        val target = file(row.id)
        return try {
            DataInputStream(target.openRead()).use { input ->
                val length = input.readInt()
                require(length in 1..MAX_HEADER)
                val header = JSONObject(String(ByteArray(length).also { input.readFully(it) }, Charsets.UTF_8))
                if (header.getString("owner") != identity(row)) {
                    target.delete()
                    return null
                }
                val items = header.getJSONArray("foods")
                val foods = List(items.length()) { items.getJSONObject(it).decodeItem() }
                val lifetime = PhotoLifetime.valueOf(header.getString("lifetime"))
                val at = header.getLong("at")
                if (lifetime.days > 0 && now - at >= lifetime.days * DAY) {
                    if (foods.isEmpty()) target.delete()
                    else write(row.id, header.put("lifetime", PhotoLifetime.NONE.name).apply { remove("imageKey") }, null)
                    return LocalMeal(foods)
                }
                val image = if (pixels && lifetime != PhotoLifetime.NONE) BitmapFactory.decodeStream(input) else null
                val fingerprint = header.optString("imageKey").ifBlank { null }
                LocalMeal(foods, image?.let { MealAttachment(it, lifetime, at, fingerprint) }, fingerprint)
            }
        } catch (_: java.io.FileNotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    // Recheck the committed row inside the file lock. A late save cannot resurrect
    // a deleted entry or write a previous revision over a newer edit.
    suspend fun save(dao: JournalDao, row: JournalEntryEntity, input: JournalEntryInput) = guarded {
        if (dao.getEntryById(row.id)?.let { it.updatedAt == row.updatedAt && identity(it) == identity(row) } == true) {
            val items = input.mealItems.takeIf { it.matchesCarbs(row.amount) }.orEmpty()
            try {
                encode(row, LocalMeal(items, input.mealPhoto), System.currentTimeMillis())
            } catch (failure: Exception) {
                // In particular, a full disk must not preserve an image the user just removed.
                if (input.mealPhoto == null) file(row.id).delete()
                throw failure
            }
        }
    }

    suspend fun load(dao: JournalDao, entry: JournalEntry): LocalMeal? = guarded {
        val row = dao.getEntryById(entry.id) ?: return@guarded null
        if (row.createdAt != entry.createdAt || row.timestamp != entry.timestamp || row.amount != entry.amount ||
            row.title != entry.title || row.entryType != JournalEntryType.CARBS.storageValue) return@guarded null
        read(row, true, System.currentTimeMillis())
    }

    suspend fun recent(dao: JournalDao): List<LocalMeal> = guarded {
        val now = System.currentTimeMillis()
        dao.recentMeals(JournalEntryType.CARBS.storageValue, now).mapNotNull { read(it, false, now) }
    }.orEmpty()

    suspend fun remove(id: Long) = guarded { file(id).delete() }

    suspend fun prune(dao: JournalDao, now: Long = System.currentTimeMillis()) = guarded {
        val files = directory.listFiles() ?: return@guarded
        val ids = files.mapNotNull { it.name.substringBefore(".meal").toLongOrNull() }.toSet()
        ids.chunked(250).forEach { batch ->
            val rows = dao.mealsById(batch).associateBy { it.id }
            for (id in batch) {
                val row = rows[id]
                if (row == null) file(id).delete() else read(row, false, now)
            }
        }
    }

    private suspend fun <T> guarded(action: suspend () -> T): T? = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                action()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Optional private storage must never retry or roll back a journal transaction.
                android.util.Log.w("LocalMeals", "Meal details unavailable")
                null
            }
        }
    }
}
