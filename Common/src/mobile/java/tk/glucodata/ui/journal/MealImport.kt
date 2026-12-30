package tk.glucodata.ui.journal

import tk.glucodata.data.food.FoodAmount
import tk.glucodata.data.food.FoodItem
import tk.glucodata.data.food.FoodSource

// Always scale the original rows. Changing a preset twice must not compound or round the weights.
internal fun List<JournalDraftFoodItem>.eaten(percent: Int): List<JournalDraftFoodItem> {
    require(percent in 1..100)
    if (percent == 100) return this
    return map { row ->
        val scaled = row.amount.copy(quantity = row.amount.quantity * percent / 100f)
        row.copy(amount = scaled, amountText = formatFoodQuantity(scaled.quantity))
    }
}

internal data class ReviewedMeal(val grams: String, val items: List<JournalDraftFoodItem>)

internal fun reviewedMeal(grams: String, items: List<JournalDraftFoodItem>): ReviewedMeal {
    val verified = requireNotNull(confirmedCarbs(grams))
    val sum = items.sumOf { it.nutrients.carbs.toDouble() }.toFloat()
    // Later edits recompute the sum. Never let them silently erase a manual correction.
    return ReviewedMeal(verified, if (sum.isFinite() && roundToTenth(sum) == verified.toFloat()) items else emptyList())
}

internal fun MealResult.foodItems(): List<JournalDraftFoodItem> {
    if (lines.totals() == null) return emptyList()
    return lines.map { line ->
        val match = requireNotNull(line.selected)
        val macros = match.per100
        val food = match.personal ?: FoodItem(
            key = "meal:${match.source}", source = FoodSource.REFERENCE, name = line.item.name,
            referenceGrams = 100f, carbs = macros.carbs.toFloat(), protein = macros.protein.toFloat(),
            fat = macros.fat.toFloat(), fiber = macros.fiber.toFloat()
        )
        if (line.item.grams > 100 * requireNotNull(food.referenceGrams)) return emptyList()
        JournalDraftFoodItem(food, FoodAmount(line.item.grams.toFloat()))
    }
}
