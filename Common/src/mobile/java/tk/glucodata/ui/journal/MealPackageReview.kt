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
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import tk.glucodata.data.food.FoodItem
import tk.glucodata.data.food.FoodMath
import tk.glucodata.data.food.FoodCatalog
import tk.glucodata.data.food.FoodSource
import tk.glucodata.data.journal.JournalFood
import tk.glucodata.R
import tk.glucodata.data.food.FoodAmount
import tk.glucodata.data.food.FoodPortionKind

/** The front supplies a search query only. A table must have a known gram basis. */
@Composable
internal fun MealPackageReview(
    bitmap: Bitmap, pack: MealPackage, draft: MealPhotoDraft,
    library: List<JournalFood>, online: Boolean, onSearch: (String, Boolean) -> Unit, confirm: (ReviewedMeal) -> Unit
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
            PackageSearch(pack, library, online, draft, onSearch, confirm)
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
        val item = JournalDraftFoodItem(food, amount, amountText, alias = pack.alias)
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

internal fun packageSuggestions(pack: MealPackage, library: List<JournalFood>): List<FoodItem> {
    val active = library.filterNot { it.isArchived }
    val words = FoodCatalog.searchLibrary(active, pack.query)
    val similar = pack.fingerprint?.let { image ->
        active.mapNotNull { food ->
            val score = food.packageImages.mapNotNull { packageSimilarity(image, it) }.maxOrNull()
            score?.let { food to it }
        }.sortedByDescending { it.second }.take(2).map { it.first }
    }.orEmpty()
    return (words + similar).distinctBy { it.id }.take(3).map { it.toFoodItem() }
}

@Composable
private fun PackageSearch(
    pack: MealPackage, library: List<JournalFood>, online: Boolean, draft: MealPhotoDraft,
    search: (String, Boolean) -> Unit, confirm: (ReviewedMeal) -> Unit
) {
    var query by remember(pack) { mutableStateOf(pack.query.take(80)) }
    var selected by remember(pack) { mutableStateOf<JournalDraftFoodItem?>(null) }
    val context = LocalContext.current
    val options by produceState(emptyList<FoodItem>(), library, pack) {
        value = withContext(Dispatchers.Default) { packageSuggestions(pack, library) }
        if (value.isEmpty() && pack.product.isNotBlank()) {
            value = try {
                MealCatalog.get(context).search(pack.product).take(3).map { match ->
                    FoodItem("meal:" + match.source, FoodSource.REFERENCE, match.name, referenceGrams = 100f,
                        carbs = match.per100.carbs.toFloat(), protein = match.per100.protein.toFloat(),
                        fat = match.per100.fat.toFloat(), fiber = match.per100.fiber.toFloat())
                }
            } catch (_: Exception) { ensureActive(); emptyList() }
        }
    }
    fun change(item: JournalDraftFoodItem?) {
        selected = item
        draft.total = ""
        draft.packageEdited = true
    }
    JournalTextField(query, { query = it.take(80); change(null) }, stringResource(R.string.journal_food_search))
    val item = selected
    if (item != null) {
        Text(item.food.name, style = MaterialTheme.typography.titleMedium)
        FoodAmountEditor(item, showUnits = true, onChange = ::change)
        OutlinedButton(onClick = { change(null) }, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.remove))
        }
        val rawAmount = item.nutrients.grams ?: item.amount.quantity
        if (rawAmount > 0f && rawAmount <= (item.food.referenceGrams ?: 1f) * 100f) {
            Text(stringResource(R.string.food_carbs_value, formatFoodQuantity(roundToTenth(item.nutrients.carbs))),
                style = MaterialTheme.typography.headlineSmall)
            MealConfirmation(draft, listOf(item), confirm)
        }
        return
    }
    if (query == pack.query.take(80) && options.isNotEmpty()) {
        val mine = options.first().libraryId != null
        Text(stringResource(if (mine) R.string.food_my_foods else R.string.food_reference_tables),
            style = MaterialTheme.typography.titleSmall)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { food ->
                SuggestionChip(onClick = {
                    change(JournalDraftFoodItem(food, FoodMath.defaultAmount(food), alias = pack.alias))
                }, label = { Text(listOfNotNull(food.brand, food.name).joinToString(" ")) })
            }
        }
    }
    Button(onClick = { search(query.trim(), false) }, enabled = query.isNotBlank(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shapes = ButtonDefaults.shapes()) {
        Text(stringResource(R.string.search))
    }
    if (online) OutlinedButton(onClick = { search(query.trim(), true) },
        enabled = query.trim().length >= FoodCatalog.MIN_QUERY_LENGTH, modifier = Modifier.fillMaxWidth(),
        shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.food_search_online)) }
}
