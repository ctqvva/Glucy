package tk.glucodata.ui.journal

import android.app.Application
import android.graphics.Bitmap
import androidx.room.Room
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.food.*
import tk.glucodata.data.journal.*
import tk.glucodata.ui.GlucosePoint

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MealRecallTests {
    private val now = System.currentTimeMillis()
    private val entry = JournalEntry(12, now, "A", JournalEntryType.CARBS, "Tea + Toast", null, 24f,
        null, 90, null, null, null, null, null, JournalEntrySource.MANUAL, null, now, now)
    private val row = JournalEntryEntity(12, now, "A", "carbs", entry.title, null, 24f, null, 90, null, null,
        source = entry.source.storageValue, sourceRecordId = null, createdAt = now, updatedAt = now, recoveryId = "one")
    private val tea = FoodItem("tea", FoodSource.LABEL, "Tea", referenceGrams = 100f, carbs = 2f, libraryId = 4)
    private val toast = FoodItem("bread", FoodSource.COMMON, "Toast", referenceGrams = 100f, carbs = 40f,
        fiber = 3.2f, portions = listOf(FoodPortion(FoodPortionKind.SLICE, 25f)))
    private val foods = listOf(JournalFoodUse(tea, FoodAmount(200f), "Зелёный 200 g"),
        JournalFoodUse(toast, FoodAmount(2f, 0)))
    private val input = JournalEntryInput(timestamp = now, type = entry.type, title = entry.title, amount = 24f,
        mealItems = foods, editLocalMeal = true)
    private fun databaseTest(test: suspend (JournalDao, LocalMeals) -> Unit) = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, HistoryDatabase::class.java).allowMainThreadQueries().build()
        try {
            val dao = db.journalDao()
            dao.upsertEntry(row)
            test(dao, LocalMeals(app))
        } finally { db.close() }
    }

    @Test fun persistedPlateRetainsUnitsAndAliasesButNeverGuessesAnOverride() = databaseTest { dao, store ->
        store.save(dao, row, input)
        val restored = requireNotNull(store.load(dao, entry))
        assertEquals(foods, restored.items)
        assertNull(restored.photo)
        assertEquals(24f, restored.draftItems(emptyList()).sumOf { it.nutrients.carbs.toDouble() }.toFloat())
        val saved = JournalFood(4, "Tea", 2f, null, null, 90, 0, false, false, 1, referenceGrams = 100f)
        assertEquals(4L, FoodCatalog.searchLibrary(listOf(saved).withMealAliases(store.recent(dao)), "зелёный").single().id)
        assertTrue(foods.matchesCarbs(24f))
        assertFalse(foods.matchesCarbs(23.9f))
        val changed = row.copy(amount = 12f)
        dao.upsertEntry(changed)
        store.save(dao, changed, input.copy(amount = 12f))
        assertNull(store.load(dao, entry.copy(amount = 12f)))
    }

    @Test fun expiryRemovesOnlyImageAndReusedIdCannotReadEither() = databaseTest { dao, store ->
        val image = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        store.save(dao, row, input.copy(mealPhoto = MealAttachment(image, PhotoLifetime.MONTH, now)))
        val app = RuntimeEnvironment.getApplication()
        val restored = requireNotNull(LocalMeals(app).load(dao, entry)?.photo)
        assertEquals(640, restored.bitmap.width)
        assertEquals(480, restored.bitmap.height)
        assertEquals(PhotoLifetime.MONTH, restored.lifetime)
        assertTrue(app.noBackupFilesDir.resolve("journal-meals/12.meal").isFile)
        store.prune(dao, now + 30 * 86_400_000L)
        assertNull(store.load(dao, entry)?.photo)
        assertEquals(foods, store.load(dao, entry)?.items)
        dao.upsertEntry(row.copy(recoveryId = "two"))
        assertNull(store.load(dao, entry))
        store.save(dao, row, input)
        assertNull(store.load(dao, entry))
    }

    @Test fun localPhotosAreOptInAndDeletionReclaimsThem() = databaseTest { dao, store ->
        val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val draft = JournalEntryDraft(type = entry.type, title = entry.title, timestamp = now, durationText = "90",
            amountText = "24", mealPhoto = MealAttachment(image, PhotoLifetime.NONE))
        assertNull(draft.toInput("mg/dL", null, emptyMap(), false)?.mealPhoto)
        val keep = input.copy(mealPhoto = MealAttachment(image, PhotoLifetime.KEEP))
        store.save(dao, row, keep)
        store.prune(dao, now + 366 * 86_400_000L)
        assertNotNull(store.load(dao, entry)?.photo)
        store.remove(row.id)
        assertNull(store.load(dao, entry))
        store.save(dao, row, keep)
        dao.deleteAllEntries()
        store.prune(dao)
        assertFalse(RuntimeEnvironment.getApplication().noBackupFilesDir.resolve("journal-meals/12.meal").exists())
    }

    @Test fun recallUsesOnlyMatchingEarlierMealsAndLimitsResults() = databaseTest { dao, _ ->
        for (i in 1..8) dao.upsertEntry(row.copy(id = i.toLong(), timestamp = now - i * MEAL_WINDOW, recoveryId = "m$i"))
        dao.upsertEntry(row.copy(id = 9, foodId = 14, recoveryId = "linked"))
        assertEquals(listOf(2L, 3L, 4L, 5L, 6L), dao.previousMeals(null, entry.title, now - MEAL_WINDOW, 1).map { it.id })
        assertEquals(9L, dao.previousMeals(14, "Renamed", now, 0).single().id)
        assertTrue(dao.previousMeals(null, "Other", now, 0).isEmpty())
    }

    @Test fun gapsMixedSourcesAndMissingBaselinesNeverProducePeakStatistics() {
        val points = (0..180 step 5).map { GlucosePoint(100f + it / 2f, "", now + it * 60_000L, sensorSerial = "A") }
        val curve = requireNotNull(mealCurve(now, points + points.last().copy(value = 900f, timestamp = now + MEAL_WINDOW + 1)))
        assertEquals(90f, curve.peakRise)
        assertNull(mealCurve(now, points.drop(1))?.peakRise)
        assertNull(mealCurve(now, points.filterIndexed { i, _ -> i !in 3..6 })?.peakRise)
        assertNull(mealCurve(now, points.dropLast(4))?.peakRise)
        assertNull(mealCurve(now, points.dropLast(1) + points.last().copy(sensorSerial = "B"))?.peakRise)
        assertNull(mealCurve(now, points.map { it.copy(value = Float.NaN) }))
        assertNull(listOf(curve, curve).medianRise())
        assertEquals(90f, listOf(curve, curve.copy(peakRise = 5f), curve.copy(peakRise = 120f)).medianRise())
    }

    @Test fun packageImagesAreLocalSuggestionsScopedToOneModelAndExpireWithThePhoto() = databaseTest { dao, store ->
        val image = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888)
        val key = requireNotNull(packageFingerprint("v1", floatArrayOf(1f, 0.5f)))
        val query = requireNotNull(packageFingerprint("v1", floatArrayOf(2f, 1f)))
        assertNull(packageFingerprint("v1", floatArrayOf(Float.NaN)))
        assertNull(packageSimilarity(query, requireNotNull(packageFingerprint("v2", floatArrayOf(1f, 0.5f)))))
        assertEquals(1.0, packageSimilarity(query, key)!!, 0.0001)
        val pack = MealPackage("", "", "", null, null, null, null, null, null, null, null, query)
        val saved = JournalFood(4, "Tea", 2f, null, null, 90, 0, false, false, 1, referenceGrams = 100f)
        val single = row.copy(amount = 4f, title = "Tea")
        dao.upsertEntry(single)
        store.save(dao, single, input.copy(mealItems = foods.take(1),
            mealPhoto = MealAttachment(image, PhotoLifetime.QUARTER, now, key)))
        val library = listOf(saved).withMealAliases(store.recent(dao))
        assertEquals(4L, packageSuggestions(pack, library).single().libraryId)
        store.prune(dao, now + 90 * 86_400_000L)
        assertTrue(packageSuggestions(pack, listOf(saved).withMealAliases(store.recent(dao))).isEmpty())
    }

    @Test fun energyCueDoesNotTurnMissingMacrosIntoZero() {
        assertEquals(1.3f, fatProteinUnits(10f, 10f))
        assertNull(fatProteinUnits(null, 10f))
        assertNull(fatProteinUnits(10f, Float.NaN))
    }
}
