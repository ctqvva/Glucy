@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui.journal

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import tk.glucodata.R
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.journal.*
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.stats.GlucoseUnit
import tk.glucodata.ui.stats.historicalDisplayPoints
import tk.glucodata.ui.stats.resolveViewModeOrNull
import tk.glucodata.ui.util.GlucoseFormatter

internal fun LocalMeal.draftItems(library: List<JournalFood>) = items.map { item ->
    val food = item.food
    // A snapshot survives recipe changes. Never write an old custom recipe or usage
    // back to a different food after an import, edit or library deletion.
    val current = library.firstOrNull { it.id == food.libraryId }
    val same = current != null && current.displayName == food.name &&
        current.carbsGrams == food.carbs && current.referenceGrams == food.referenceGrams &&
        current.proteinGrams == food.protein && current.fatGrams == food.fat &&
        current.fiberGrams == food.fiber && current.portions == food.portions &&
        current.isLiquid == food.isLiquid && current.barcode == food.barcode
    val snapshot = if (same) current!!.toFoodItem() else food.copy(libraryId = null)
    JournalDraftFoodItem(snapshot, item.amount, alias = item.alias, rememberUse = same)
}

internal fun List<JournalFood>.withMealAliases(meals: List<LocalMeal>): List<JournalFood> {
    val aliases = meals.flatMap { meal -> meal.items.map { it to meal.fingerprint } }
        .filter { it.first.alias.isNotBlank() || it.second != null }.groupBy { it.first.food.libraryId }
    return map { food ->
        val matches = aliases[food.id].orEmpty().filter { (it, _) ->
            it.food.name == food.displayName && it.food.carbs == food.carbsGrams &&
                it.food.referenceGrams == food.referenceGrams
        }
        if (matches.isEmpty()) food else food.copy(
            localAliases = matches.map { it.first.alias }.filter(String::isNotBlank).distinct(),
            packageImages = matches.mapNotNull { it.second }.take(3)
        )
    }
}

@Composable
internal fun RepeatMeals(meals: List<LocalMeal>, repeat: (LocalMeal) -> Unit) {
    Column {
        Text(stringResource(R.string.meal_repeat), style = MaterialTheme.typography.titleSmall)
        meals.filter { it.items.size > 1 }.distinctBy { meal -> meal.items.map { it.food.name } }
            .take(3).forEach { meal ->
                val title = meal.items.joinToString(" + ") { it.food.name }
                val carbs = meal.items.sumOf { tk.glucodata.data.food.FoodMath.nutrients(it.food, it.amount).carbs.toDouble() }.toFloat()
                FilledTonalButton(shapes = ButtonDefaults.shapes(), onClick = { repeat(meal) }, modifier = Modifier.fillMaxWidth()) {
                    Text(title + " · " + stringResource(R.string.food_carbs_value, formatFoodQuantity(roundToTenth(carbs))))
                }
            }
    }
}

@Composable
internal fun MealPhotoRetention(photo: MealAttachment, change: (MealAttachment) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val labels = mapOf(PhotoLifetime.NONE to R.string.off, PhotoLifetime.MONTH to R.string.export_range_30_days,
        PhotoLifetime.QUARTER to R.string.export_range_90_days, PhotoLifetime.KEEP to R.string.meal_until_deleted)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        MealPreview(photo.bitmap)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.meal_keep_local), style = MaterialTheme.typography.bodyMedium)
            FilledTonalButton(shapes = ButtonDefaults.shapes(), onClick = { open = true }) {
                Text(stringResource(labels.getValue(photo.lifetime)), Modifier.weight(1f, fill = false))
                Spacer(Modifier.width(8.dp))
                Icon(Symbols.ExpandMoreFilled, null)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                labels.forEach { (lifetime, label) ->
                    DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                        open = false
                        if (lifetime != photo.lifetime) change(MealAttachment(photo.bitmap, lifetime, fingerprint = photo.fingerprint))
                    })
                }
            }
        }
    }
}

internal const val MEAL_WINDOW = 3 * 60 * 60_000L
private const val MAX_GAP = 10 * 60_000L

internal data class MealCurve(val start: Long, val points: List<GlucosePoint>, val peakRise: Float?, val carbs: Float? = null)

internal fun mealCurve(start: Long, readings: List<GlucosePoint>): MealCurve? {
    val points = readings.filter { it.timestamp in (start - MAX_GAP)..(start + MEAL_WINDOW) &&
        it.value.isFinite() && it.value > 0f && !it.sensorSerial.isNullOrBlank() }.sortedBy { it.timestamp }
    val baseline = points.lastOrNull { it.timestamp <= start }
    val after = points.filter { it.timestamp >= start }
    if (after.size < 2) return null
    // A peak relative to the meal needs a measured baseline, a full window and one continuous source.
    val covered = baseline != null && after.last().timestamp >= start + MEAL_WINDOW - MAX_GAP &&
        (listOf(baseline) + after).zipWithNext().all { (a, b) ->
            b.timestamp - a.timestamp in 0..MAX_GAP && a.sensorSerial == b.sensorSerial && a.source == b.source
        }
    return MealCurve(start, after, if (covered) (after.maxOf { it.value } - baseline.value).coerceAtLeast(0f) else null)
}

internal fun List<MealCurve>.medianRise(): Float? {
    val rises = mapNotNull { it.peakRise }.sorted()
    if (rises.size < 3) return null
    return (rises[(rises.size - 1) / 2] + rises[rises.size / 2]) / 2f
}

internal fun fatProteinUnits(protein: Float?, fat: Float?): Float? {
    if (protein == null || fat == null || !protein.isFinite() || !fat.isFinite() || protein < 0 || fat < 0) return null
    return ((4f * protein + 9f * fat) / 100f).takeIf { it.isFinite() }
}

@Composable
internal fun MealRecall(draft: JournalEntryDraft, entry: JournalEntry?, unit: String, macros: Boolean) {
    val context = LocalContext.current
    val title = draft.title.trim()
    val key = draft.foodId
    var expanded by remember(key, title, entry?.id) { mutableStateOf(false) }
    val previous by produceState(emptyList<JournalEntryEntity>(), key, title, draft.timestamp, entry?.id) {
        value = emptyList()
        if (key == null && (title.isBlank() || title == context.getString(R.string.journal_type_food) || title.length >= 80)) return@produceState
        value = try {
            HistoryDatabase.getInstance(context).journalDao().previousMeals(key, title, minOf(draft.timestamp, System.currentTimeMillis()) - MEAL_WINDOW, entry?.id ?: -1)
        } catch (_: Exception) { ensureActive(); emptyList() }
    }
    val current = entry?.takeIf { it.timestamp == draft.timestamp && it.title == title && it.foodId == key &&
        it.timestamp <= System.currentTimeMillis() - MEAL_WINDOW }
    val times = (listOfNotNull(current?.let { Triple(it.timestamp, it.sensorSerial, it.amount) }) +
        previous.map { Triple(it.timestamp, it.sensorSerial, it.amount) }).take(5)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (macros && draft.foodItems.all { it.food.protein != null && it.food.fat != null }) {
            val fpu = fatProteinUnits(draft.proteinText.replace(',', '.').toFloatOrNull(), draft.fatText.replace(',', '.').toFloatOrNull())
            if (fpu != null) Text(stringResource(R.string.meal_fpu, formatFoodQuantity(roundToTenth(fpu))),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (times.isEmpty()) return@Column
        FilledTonalButton(shapes = ButtonDefaults.shapes(), onClick = { expanded = !expanded }) {
            Text(stringResource(R.string.meal_history, times.size), Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(8.dp))
            Icon(if (expanded) Symbols.ExpandLessFilled
                else Symbols.ExpandMoreFilled, null)
        }
        if (!expanded) return@Column
        val curves by produceState<List<MealCurve>?>(null, times, unit) {
            value = null
            value = try {
                withContext(Dispatchers.IO) {
                    val repository = HistoryRepository(context)
                    val displayUnit = if (GlucoseFormatter.isMmol(unit)) GlucoseUnit.MMOL else GlucoseUnit.MGDL
                    times.mapNotNull { (start, serial, carbs) ->
                        val readings = repository.loadMergedWindow(serial, start - MAX_GAP, start + MEAL_WINDOW)
                        val mode = serial?.let { resolveViewModeOrNull(it) } ?: 0
                        mealCurve(start, historicalDisplayPoints(readings, mode, displayUnit, serial))?.copy(carbs = carbs)
                    }
                }
            } catch (_: Exception) { ensureActive(); emptyList() }
        }
        val data = curves
        if (data == null) LinearProgressIndicator(Modifier.fillMaxWidth())
        else if (data.isEmpty()) Text(stringResource(R.string.no_data_available))
        else MealChart(data, unit)
    }
}

@Composable
internal fun MealChart(curves: List<MealCurve>, unit: String) {
    val context = LocalContext.current
    fun glucose(mg: Float) = formatJournalDisplayGlucose(mg, unit, context)
    val color = MaterialTheme.colorScheme.primary
    val min = curves.minOf { curve -> curve.points.minOf { it.value } }
    val max = curves.maxOf { curve -> curve.points.maxOf { it.value } }
    curves.medianRise()?.let { rise ->
        Text(stringResource(R.string.meal_median, glucose(rise), unit, curves.count { it.peakRise != null }),
            style = MaterialTheme.typography.titleSmall)
    }
    curves.forEach { curve ->
        val whenLogged = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(curve.start))
        val range = glucose(curve.points.minOf { it.value }) + "–" + glucose(curve.points.maxOf { it.value }) + " " + unit
        val portion = curve.carbs?.let { stringResource(R.string.food_carbs_value, formatFoodQuantity(it)) }
        Text(listOfNotNull(whenLogged, portion).joinToString(" · "), style = MaterialTheme.typography.titleSmall)
        Text(range, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Canvas(Modifier.fillMaxWidth().height(64.dp).padding(4.dp).semantics { contentDescription = "$whenLogged · $range" }) {
            // Dots mark measurements. Never connect across a gap, sensor or source switch.
            var last: Offset? = null
            curve.points.forEachIndexed { index, p ->
                val x = size.width * (p.timestamp - curve.start) / MEAL_WINDOW
                val y = if (max == min) size.height / 2 else size.height * (max - p.value) / (max - min)
                val spot = Offset(x, y)
                val previous = curve.points.getOrNull(index - 1)
                if (previous != null && p.sensorSerial == previous.sensorSerial && p.source == previous.source &&
                    p.timestamp - previous.timestamp in 1..MAX_GAP) {
                    drawLine(color, requireNotNull(last), spot, 1.5.dp.toPx())
                }
                drawCircle(color, 2.dp.toPx(), spot)
                last = spot
            }
        }
    }
    CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides androidx.compose.ui.unit.LayoutDirection.Ltr) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            for (h in 0..3) Text(stringResource(R.string.hours_short, h), style = MaterialTheme.typography.labelSmall)
        }
    }
}
