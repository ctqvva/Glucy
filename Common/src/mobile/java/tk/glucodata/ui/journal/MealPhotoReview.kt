@file:OptIn(ExperimentalMaterial3Api::class)

package tk.glucodata.ui.journal

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.NumberFormat
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import tk.glucodata.R
import tk.glucodata.data.food.CommonFoods
import tk.glucodata.data.journal.JournalFood
import tk.glucodata.data.food.FoodPortionKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.ui.StatusPalette
import tk.glucodata.ui.components.AdaptiveButtonRow
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.util.ConnectedButtonGroup

private fun grams(value: Double) = formatFoodQuantity(roundToTenth(value.toFloat()))

@Composable
internal fun MealPreview(bitmap: Bitmap, showEntirePhoto: Boolean = false) {
    var zoom by remember { mutableStateOf(false) }
    Image(bitmap.asImageBitmap(), stringResource(R.string.meal_photo_heading),
        Modifier.size(80.dp).clip(MaterialTheme.shapes.large).clickable { zoom = true },
        contentScale = if (showEntirePhoto) ContentScale.Fit else ContentScale.Crop)
    if (zoom) Dialog(onDismissRequest = { zoom = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        var scale by remember { mutableFloatStateOf(1f) }
        var pan by remember { mutableStateOf(Offset.Zero) }
        val state = rememberTransformableState { change, offset, _ ->
            scale = (scale * change).coerceIn(1f, 6f)
            pan = if (scale == 1f) Offset.Zero else pan + offset
        }
        Surface(Modifier.fillMaxSize()) {
            Box(Modifier.safeDrawingPadding()) {
                Image(bitmap.asImageBitmap(), stringResource(R.string.meal_photo_heading), Modifier.fillMaxSize()
                    .transformable(state).graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = pan.x.coerceIn(-size.width * (scale-1)/2, size.width * (scale-1)/2)
                        translationY = pan.y.coerceIn(-size.height * (scale-1)/2, size.height * (scale-1)/2)
                    })
                FilledTonalButton(onClick = { zoom = false }, modifier = Modifier.align(Alignment.BottomCenter),
                    shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.navigate_back)) }
            }
        }
    }
}

@Composable
internal fun MacroSummary(lines: List<MealLine>, onClick: () -> Unit) {
    val total = lines.totals()
    val accent = if (total == null) StatusPalette.warning() else StatusPalette.success()
    Surface(onClick = onClick, modifier = Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        AnimatedContent(total, label = "meal totals") { values ->
            Column(Modifier.padding(horizontal = 20.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (values == null) {
                    Text(stringResource(R.string.meal_check_items), color = accent)
                } else {
                    Text("≈ " + stringResource(R.string.food_carbs_value, grams(values.carbs)),
                        style = MaterialTheme.typography.headlineSmall, color = accent)
                    Text(macroDetails(values), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun macroDetails(total: MealMacros) = listOf(stringResource(R.string.journal_food_protein_short, grams(total.protein)),
    stringResource(R.string.journal_food_fat_short, grams(total.fat)),
    stringResource(R.string.food_fiber) + " " + stringResource(R.string.unit_carbs_value, grams(total.fiber)))
    .joinToString(" · ") { it.replace(' ', '\u00a0') }

@Composable
private fun ReviewSummary(bitmap: Bitmap?, result: MealResult) {
    val total = result.lines.totals()
    val cloud = result.cloud
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        if (bitmap != null) MealPreview(bitmap)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (cloud.isNotEmpty()) {
                Text(CHAT_GPT, style = MaterialTheme.typography.labelLarge)
                Text(stringResource(R.string.meal_photo_range, cloud.sumOf { it.low }, cloud.sumOf { it.high }),
                    style = MaterialTheme.typography.titleLarge)
            }
            if (total == null) {
                Text(stringResource(R.string.meal_check_items), color = StatusPalette.warning())
            } else {
                Text("≈ " + stringResource(R.string.food_carbs_value, grams(total.carbs)),
                    style = if (cloud.isEmpty()) MaterialTheme.typography.headlineSmallEmphasized
                        else MaterialTheme.typography.titleMedium, color = StatusPalette.success())
                Text(macroDetails(total), style = MaterialTheme.typography.bodyMedium)
                Text(stringResource(R.string.meal_catalog_carbs), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun IngredientRow(index: Int, count: Int, line: MealLine, original: EstimatedFood?, expanded: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val choice = line.selected
    val label = line.item.name.ifBlank { stringResource(R.string.journal_type_food) }
    val portion = if (line.item.grams > 0) " · " + stringResource(R.string.unit_carbs_value, line.item.grams.toString()) else ""
    val detail = when {
        original != null -> stringResource(R.string.meal_photo_range, original.low, original.high)
        choice == null || line.item.grams <= 0 -> stringResource(R.string.meal_check_items)
        else -> stringResource(R.string.food_carbs_value, grams(choice.per100.portion(line.item.grams).carbs))
    }
    SettingsItem(
        title = label.replaceFirstChar { it.titlecase() } + portion,
        subtitle = if (choice?.personal == null) detail else stringResource(R.string.food_my_foods) + " · " + detail,
        position = foodCardPosition(index, count),
        onClick = if (enabled) onClick else null,
        trailingContent = {
            when {
                expanded -> Icon(Symbols.ExpandLessFilled, stringResource(R.string.edit))
                choice == null -> Icon(Symbols.SearchFilled, stringResource(R.string.journal_food_search),
                    tint = StatusPalette.warning())
                else -> Icon(Symbols.EditFilled, stringResource(R.string.edit))
            }
        }
    )
}

@Composable
private fun MealMatch.details() = (if (personal == null) source else stringResource(R.string.food_my_foods)) +
    " · " + stringResource(R.string.food_carbs_value, grams(per100.carbs)) +
    " / " + stringResource(R.string.unit_carbs_value, "100")

@Composable
private fun IngredientSearch(line: MealLine?, library: List<JournalFood>, onSelect: (MealMatch) -> Unit) {
    val context = LocalContext.current
    var query by remember { mutableStateOf("") }
    var choices by remember(query, line?.choices, library) { mutableStateOf(emptyList<MealMatch>()) }
    LaunchedEffect(query, line?.choices, library) {
        if (query.isNotBlank()) delay(180)
        val mine = withContext(Dispatchers.Default) { personalMatches(library, query.ifBlank { line?.item?.name.orEmpty() }) }
        choices = mine + if (query.isBlank()) line?.choices.orEmpty() else {
            try { MealCatalog.get(context).search(query) } catch (_: Exception) { ensureActive(); emptyList() }
        }
    }
    FoodSearchField(query = query, onQueryChange = { query = it.take(80) }, active = false,
        onActivate = {}, onClose = null, onScan = null)
    val alternatives = choices.filterNot { it == line?.selected }
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        alternatives.forEachIndexed { index, option ->
            SettingsItem(title = option.name, subtitle = option.details(), position = foodCardPosition(index, alternatives.size),
                onClick = { onSelect(option); query = "" })
        }
    }
}

// Only link exact SR records to their matching staples. The portion and
// translated label come from the same table as manual Food entry.
private val pieceKeys = mapOf(
    "SR 169105" to "mandarin", "SR 169097" to "orange", "SR 171688" to "apple",
    "SR 173944" to "banana", "SR 169118" to "pear", "SR 169928" to "peach",
    "SR 174673" to "grapefruit", "SR 167746" to "lemon", "SR 170457" to "tomato",
    "SR 168409" to "cucumber"
)

@Composable
private fun PiecePresets(line: MealLine, onSelect: (MealLine) -> Unit) {
    val selected = line.selected ?: return
    if (selected.source !in pieceKeys) return
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val staples by produceState<CommonFoods?>(null, context, locale) {
        value = withContext(Dispatchers.IO) { CommonFoods.get(context, locale) }
    }
    val foods = staples ?: return
    // Include the other fruit only for the explicit orange / mandarin pair.
    val choices = listOf(selected) + line.choices.filter {
        it != selected && setOf(it.source, selected.source) == setOf("SR 169105", "SR 169097")
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        choices.forEach { option ->
            val key = pieceKeys.getValue(option.source)
            val food = foods.byKey(CommonFoods.KEY_PREFIX + key) ?: return@forEach
            val piece = food.portions.firstOrNull { it.kind == FoodPortionKind.PIECE } ?: return@forEach
            val weight = piece.grams.toInt()
            SuggestionChip(onClick = {
                onSelect(line.copy(item = MealIngredient(key, "raw", weight), selected = option, edited = true))
            }, label = { Text(food.name + " · " + stringResource(R.string.unit_carbs_value, weight.toString())) })
        }
    }
}

@Composable
private fun IngredientEditor(line: MealLine, library: List<JournalFood>, onDone: () -> Unit, onChange: (MealLine?) -> Unit) {
    JournalStepperField(
        value = line.item.grams.takeIf { it > 0 }?.toString().orEmpty(),
        onValueChange = { input ->
            if (input.isEmpty()) onChange(line.weight(0))
            else input.toIntOrNull()?.takeIf { it in 1..5000 }?.let { onChange(line.weight(it)) }
        },
        onStep = { onChange(line.weight((line.item.grams + it * 25).coerceIn(1, 5000))) },
        label = stringResource(R.string.food_weight), suffix = stringResource(R.string.unit_carbs_value, "").trim(),
        keyboardType = KeyboardType.Number
    )
    line.selected?.let {
        Text(it.name + " · " + it.details(), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    IngredientSearch(line, library) { option ->
        onChange(line.copy(item = MealIngredient(option.name.take(64), "unknown", line.item.grams),
            selected = option, edited = true))
    }
    AdaptiveButtonRow(Modifier.fillMaxWidth()) {
        OutlinedButton(onClick = { onChange(null) }, shapes = ButtonDefaults.shapes()) {
            Icon(Symbols.DeleteFilled, null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.remove))
        }
        FilledTonalButton(onClick = onDone, shapes = ButtonDefaults.shapes()) {
            Text(stringResource(R.string.libre_setup_done))
        }
    }
}

@Composable
internal fun MealPhotoReview(bitmap: Bitmap?, draft: MealPhotoDraft, session: GemmaSession?, picker: FoodPickerState?, confirm: (ReviewedMeal) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val result = draft.edited ?: requireNotNull(draft.initial)
    var total by draft::total
    var adding by remember { mutableStateOf(false) }
    var expanded by remember { mutableIntStateOf(-1) }
    var hint by draft::hint
    var busy by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var sources by remember { mutableStateOf(false) }
    var showHint by remember { mutableStateOf(false) }
    val reviewing = !adding && !showHint && expanded < 0
    fun update(next: MealResult) {
        total = ""
        if (next.lines.totals() == null) draft.eatenPercent = 100
        draft.edited = next
    }
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ReviewSummary(bitmap, result)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.meal_ingredients), style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f))
            MealIconButton(Symbols.InfoFilled, R.string.food_sources) { sources = true }
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            result.lines.forEachIndexed { index, line ->
                key(index) {
                    IngredientRow(index, result.lines.size, line, result.cloud.getOrNull(index), expanded == index, !busy && !showHint && !adding) {
                        expanded = if (expanded == index) -1 else index
                    }
                    if (!busy && (expanded == index || (reviewing && result.lines.size == 1))) {
                        PiecePresets(line) { replacement ->
                            update(result.revised(result.lines.toMutableList().apply { set(index, replacement) }))
                        }
                    }
                    if (expanded == index && !busy) {
                        Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            IngredientEditor(line, picker?.library.orEmpty(), onDone = { expanded = -1 }) { replacement ->
                                val rows = result.lines.toMutableList()
                                if (replacement == null) { rows.removeAt(index); expanded = -1 }
                                else rows[index] = replacement
                                update(result.revised(rows))
                            }
                        }
                    }
                }
            }
        }
        if (busy) {
            session?.stage?.let { GemmaStatus(it) }
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            if (adding) {
                IngredientSearch(null, picker?.library.orEmpty()) { option ->
                    val item = MealIngredient(option.name.take(64), "unknown", 100)
                    val line = MealLine(item, listOf(option), option, edited = true)
                    expanded = result.lines.size
                    update(result.revised(result.lines + line))
                    adding = false
                }
                FilledTonalButton(onClick = { adding = false }, modifier = Modifier.fillMaxWidth(),
                    shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
            } else if (reviewing) AdaptiveButtonRow(Modifier.fillMaxWidth(), lastFills = true) {
                if (result.lines.size < 12) FilledTonalButton(onClick = { adding = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp), shapes = ButtonDefaults.shapes()) {
                    Icon(Symbols.AddFilled, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.additem))
                }
                FilledTonalButton(onClick = { showHint = true },
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 12.dp), shapes = ButtonDefaults.shapes()) {
                    Icon(Symbols.EditNoteFilled, null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.meal_hint))
                }
            }
            if (showHint) {
                JournalTextField(value = hint, onValueChange = { hint = it.take(240) },
                    label = stringResource(R.string.meal_hint_example))
                AdaptiveButtonRow(Modifier.fillMaxWidth()) {
                    OutlinedButton(onClick = {
                        hint = ""
                        failed = false
                        showHint = false
                    }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
                    MealDictation { hint = it.take(240) }
                    Button(enabled = hint.isNotBlank(), onClick = {
                        busy = true
                        failed = false
                        expanded = -1
                        scope.launch {
                            try {
                                update(reviseMeal(context, result, hint, session))
                                hint = ""
                                showHint = false
                            } catch (_: Exception) {
                                ensureActive()
                                failed = true
                            } finally { busy = false }
                        }
                    }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.clone_apply)) }
                }
            }
            if (failed) Text(stringResource(R.string.meal_hint_failed), color = MaterialTheme.colorScheme.error)
        }
        if (reviewing) {
            val plate = result.foodItems()
            if (plate.isNotEmpty()) {
                Text(stringResource(R.string.meal_eaten), style = MaterialTheme.typography.titleMedium)
                val percent = NumberFormat.getPercentInstance()
                ConnectedButtonGroup(
                    options = listOf(25, 50, 75, 100),
                    selectedOption = draft.eatenPercent,
                    onOptionSelected = {
                        if (it != draft.eatenPercent) {
                            total = ""
                            draft.eatenPercent = it
                        }
                    },
                    label = {}, labelText = { percent.format(it / 100.0) },
                    modifier = Modifier.fillMaxWidth(), itemHeight = 48.dp,
                    selectedContainerColor = journalTypeSelectedContainerColor(
                        tk.glucodata.data.journal.JournalEntryType.CARBS, MaterialTheme.colorScheme.surfaceContainerHigh),
                    selectedContentColor = MaterialTheme.colorScheme.onSurface
                )
            }
            val eaten = plate.eaten(draft.eatenPercent)
            if (eaten.isNotEmpty() && draft.eatenPercent != 100) {
                val carbs = eaten.sumOf { it.nutrients.carbs.toDouble() }.toFloat()
                Text("≈ " + stringResource(R.string.food_carbs_value, formatFoodQuantity(roundToTenth(carbs))),
                    style = MaterialTheme.typography.titleLarge)
            }
            MealConfirmation(draft, if (picker == null) emptyList() else eaten, confirm)
        }
    }
    if (sources) {
        val credits by produceState("", context) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                context.assets.open("foods/meal-sources.txt").bufferedReader().use { it.readText() }
            }
        }
        AlertDialog(onDismissRequest = { sources = false }, title = { Text(stringResource(R.string.food_sources)) },
            text = { Text(credits, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(onClick = { sources = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.close)) }
            })
    }
}

@Composable
internal fun MealConfirmation(draft: MealPhotoDraft, items: List<JournalDraftFoodItem>, confirm: (ReviewedMeal) -> Unit) {
    var total by draft::total
    val confirmed = confirmedCarbs(total)?.let { reviewedMeal(it, items) }
    Text(stringResource(R.string.meal_photo_warning), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    if (confirmed != null && confirmed.items.isEmpty()) {
        Text(stringResource(R.string.meal_total_only), style = MaterialTheme.typography.bodyMedium)
    }
    JournalTextField(value = total, onValueChange = { total = it }, singleLine = true,
        label = stringResource(R.string.meal_photo_total), isError = total.isNotEmpty() && confirmed == null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
    Button(enabled = confirmed != null, onClick = { confirmed?.let(confirm) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shapes = ButtonDefaults.shapes()) {
        Icon(Symbols.CheckFilled, null)
        Spacer(Modifier.width(8.dp))
        Text(stringResource(R.string.confirm))
    }
}

@Composable
internal fun MealDiscard(draft: MealPhotoDraft) {
    var discard by draft::discard
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.lumiflex_discard_changes_title)) },
        confirmButton = {
            TextButton(onClick = draft.dismiss, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.app_updates_action_discard)) }
        },
        dismissButton = {
            TextButton(onClick = { discard = false }, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.cancel)) }
        }
    )
}
