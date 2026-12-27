package tk.glucodata.ui.journal

import android.app.Application
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.data.food.FoodAmount
import tk.glucodata.data.food.FoodMath
import tk.glucodata.data.food.FoodSource
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.data.journal.JournalFood

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
class MealPackageTests {
    private val label = """{"brand":"Луг","product":"Йогурт","variant":"Ягоды","net_g":"300","serving_g":"50","basis":"serving","carbs":"12,5","protein":"4","fat":"2","fiber":"1","convention":"total"}"""
    private val draft = JournalEntryDraft(type = JournalEntryType.CARBS, timestamp = 42L, durationText = "180", note = "keep")

    @Test fun labelKeepsItsOwnBasisAndScalesOnce() {
        val pack = readPackage(label)
        assertEquals("Луг Йогурт Ягоды", pack.query)
        val food = pack.food(pack.name, pack.includesFiber!!)!!
        assertEquals(FoodSource.LABEL, food.source)
        assertEquals(50f, food.referenceGrams)
        assertEquals(11.5f, food.carbs)
        assertEquals(12.5f, pack.food(pack.name, false)!!.carbs)
        val halfPack = FoodMath.nutrients(food, FoodAmount(0.5f, 1))
        assertEquals(150f, halfPack.grams)
        assertEquals(34.5f, halfPack.carbs)
        assertEquals(12f, halfPack.protein)
        assertEquals(3f, halfPack.fiber)
        assertEquals(6f, halfPack.fat)
        assertNotEquals(food.key, pack.copy(net = 150.0).food(pack.name, true)!!.key)
    }

    @Test fun frontIsOnlyAQueryAndMissingValuesStayMissing() {
        val obj = JSONObject(label)
        for (key in listOf("basis", "carbs", "protein", "fat", "fiber", "convention")) obj.put(key, "")
        val front = readPackage(obj.toString())
        assertNull(front.food(front.name, false))
        assertEquals("Луг Йогурт Ягоды", front.query)
        val partial = readPackage(obj.put("basis", "100g").put("carbs", "20").toString())
        assertNull(partial.includesFiber)
        assertNull(partial.food(partial.name, true))
        val food = partial.food(partial.name, false)!!
        assertNull(food.protein)
        val meal = reviewedMeal("20", listOf(JournalDraftFoodItem(food, FoodAmount(100f))))
        assertEquals("", draft.withReviewedMeal(meal, true).proteinText)
    }

    @Test fun malformedAmbiguousOrImpossibleColumnsFailClosed() {
        for ((key, value) in listOf("carbs" to "-2", "carbs" to "12 g", "fat" to "48", "basis" to "100ml",
            "net_g" to "1,000", "serving_g" to "", "convention" to "unknown", "protein" to "NaN",
            "product" to "a\u202Eb", "carbs" to "5000", "basis" to "")) {
            assertTrue(key, runCatching { readPackage(JSONObject(label).put(key, value).toString()) }.isFailure)
        }
        assertNull(readPackage(label).copy(fiber = 24.0).food("X", true))
        assertTrue(runCatching { readPackage(label + "{}") }.isFailure)
    }

    private fun line(name: String, grams: Int): MealLine {
        val match = MealMatch(name, "ref $name", MealMacros(10.0, 4.0, 2.0, 3.0))
        return MealLine(MealIngredient(name, "raw", grams), listOf(match), match)
    }

    @Test fun reviewedRowsGoThroughNormalPlateEditingAndOnlySaveLearnsUses() {
        val rows = MealResult("bowl", listOf(line("A", 50), line("B", 150))).foodItems()
        val entry = draft.withReviewedMeal(reviewedMeal("20", rows), true)
        assertEquals("A + B", entry.title)
        assertEquals("keep", entry.note)
        assertEquals("180", entry.durationText)
        assertEquals("4", entry.proteinText)
        assertEquals("6", entry.fatText)
        assertEquals(6f, entry.foodItems.last().nutrients.fiber)
        val input = entry.toInput("mmol/L", null, emptyMap(), true)!!
        assertEquals(2, input.foodUses.size)
        assertNull(input.foodId)
        assertEquals("25", entry.withFoodItems(rows + rows.first(), true).amountText)
        assertEquals("", draft.withReviewedMeal(reviewedMeal("20", rows), false).fatText)
    }

    @Test fun fractionScalesAllNutrientsFromTheOriginalAndPreservesSubGramAmounts() {
        val plate = MealResult("bowl", listOf(line("A", 101), line("B", 3))).foodItems()
        val eaten = plate.eaten(75)
        assertEquals(75.75f, eaten.first().amount.quantity)
        assertEquals(2.25f, eaten.last().amount.quantity)
        assertEquals(7.8, eaten.sumOf { it.nutrients.carbs.toDouble() }, 0.0001)
        assertEquals(3.12, eaten.sumOf { it.nutrients.fiber!!.toDouble() }, 0.0001)
        assertEquals(101f, plate.eaten(100).first().amount.quantity)
        assertEquals(2, reviewedMeal("7.8", eaten).items.size)
    }

    @Test fun independentCorrectionOrMissingMatchNeverImportsConflictingRows() {
        val a = line("A", 100)
        val result = MealResult("plate", listOf(a))
        val entry = draft.withReviewedMeal(reviewedMeal("8,5", result.foodItems()), true)
        assertTrue(entry.foodItems.isEmpty())
        assertEquals("8.5", entry.amountText)
        assertFalse(entry.recordFoodUses)
        assertTrue(result.revised(listOf(a, a.copy(selected = null))).foodItems().isEmpty())
        assertTrue(runCatching { reviewedMeal("0", result.foodItems()) }.isFailure)
    }

    @Test fun personalSuggestionsKeepIdentityAndUseActualReferenceWeight() {
        val saved = JournalFood(14L, "Oat bar", 10f, 1f, 2f, 90, 0, false, false, 1,
            referenceGrams = 25f, fiberGrams = 3f, brand = "Example")
        val match = personalMatches(listOf(saved, saved.copy(isArchived = true), saved.copy(isLiquid = true),
            saved.copy(referenceGrams = null)), "oat").single()
        assertEquals(40.0, match.per100.carbs, 0.001)
        val row = line("Oat bar", 50).copy(selected = match)
        val item = MealResult("plate", listOf(row)).foodItems().single()
        assertEquals(14L, item.food.libraryId)
        assertEquals(20f, item.nutrients.carbs)
    }

    @Test fun firstDescriptionIsNotACorrection() {
        val prompt = componentPrompt(description = "60 g uncooked pasta")
        assertTrue(prompt.contains("60 g uncooked pasta"))
        assertFalse(prompt.contains("ONLY changed"))
        assertFalse(prompt.contains("Correction:"))
    }
}
