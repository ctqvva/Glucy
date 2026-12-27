@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package tk.glucodata.ui.journal

import android.graphics.Bitmap
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.data.food.FoodAmount
import tk.glucodata.data.food.FoodPortionKind

/** The front supplies a search query only. A table must have a known gram basis. */
@Composable
internal fun MealPackageReview(
    bitmap: Bitmap, pack: MealPackage, draft: MealPhotoDraft,
    onSearch: (String) -> Unit, confirm: (ReviewedMeal) -> Unit
) {
    var name by remember(pack) { mutableStateOf(pack.name.take(80)) }
    var includesFiber by remember(pack) { mutableStateOf(pack.includesFiber) }
    var amount by remember(pack) { mutableStateOf(FoodAmount(pack.basis?.toFloat() ?: 0f)) }
    var amountText by remember(pack) { mutableStateOf(formatFoodQuantity(amount.quantity)) }
    fun changed() {
        draft.total = ""
        draft.packageEdited = true
    }
    fun weight(grams: Double) {
        changed()
        amount = FoodAmount(grams.toFloat())
        amountText = formatFoodQuantity(amount.quantity)
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            MealPreview(bitmap, showEntirePhoto = true)
            Column(Modifier.weight(1f)) {
                if (pack.brand.isNotBlank()) Text(pack.brand, style = MaterialTheme.typography.titleMedium)
                pack.net?.let { Text(stringResource(R.string.food_portion_package) + " · " + foodWeightText(it.toFloat(), false)) }
                if (pack.basis == null) Text(pack.name)
            }
        }
        if (pack.basis == null) {
            var query by remember(pack) { mutableStateOf(pack.query.take(80)) }
            JournalTextField(query, { query = it.take(80); changed() }, stringResource(R.string.journal_food_search))
            Button(onClick = { onSearch(query.trim()) }, enabled = query.isNotBlank(),
                modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.search))
            }
            return@Column
        }
        JournalTextField(name, { name = it.take(80); changed() }, stringResource(R.string.name).trimEnd(':', ' '))
        Text(stringResource(R.string.meal_label) + " · " + foodWeightText(pack.basis.toFloat(), false),
            style = MaterialTheme.typography.titleMedium)
        val cells = listOf(R.string.food_carbs to pack.carbs, R.string.journal_food_protein to pack.protein,
            R.string.journal_food_fat to pack.fat, R.string.food_fiber to pack.fiber)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            cells.forEach { (label, value) ->
                Column {
                    Text(stringResource(label), style = MaterialTheme.typography.labelLarge)
                    Text(value?.let { stringResource(R.string.unit_carbs_value, formatFoodQuantity(it.toFloat())) } ?: "—")
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf(false, true).forEach { total ->
                FilterChip(selected = includesFiber == total, onClick = { includesFiber = total; changed() },
                    label = { Text(stringResource(if (total) R.string.meal_includes_fiber else R.string.meal_excludes_fiber)) })
            }
        }
        val food = includesFiber?.let { pack.food(name, it) }
        if (food == null) {
            if (includesFiber != null && name.isNotBlank()) Text(stringResource(R.string.meal_photo_failed), color = MaterialTheme.colorScheme.error)
            return@Column
        }
        val item = JournalDraftFoodItem(food, amount, amountText)
        FoodAmountEditor(item, showUnits = false) { changed(); amount = it.amount; amountText = it.amountText }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SuggestionChip(onClick = { weight(100.0) }, label = { Text(foodWeightText(100f, false)) })
            food.portions.forEach { portion ->
                if (portion.kind == FoodPortionKind.PACKAGE) {
                    SuggestionChip(onClick = { weight(portion.grams / 2.0) }, label = { Text("½ " + foodPortionName(portion)) })
                }
                SuggestionChip(onClick = { weight(portion.grams.toDouble()) }, label = { Text(foodPortionLabel(portion, false)) })
            }
        }
        val grams = item.nutrients.grams ?: return@Column
        if (grams <= 0f || grams > 100 * pack.basis) return@Column
        Text(stringResource(R.string.food_carbs_value, formatFoodQuantity(roundToTenth(item.nutrients.carbs))),
            style = MaterialTheme.typography.headlineSmall)
        MealConfirmation(draft, listOf(item), confirm)
    }
}
