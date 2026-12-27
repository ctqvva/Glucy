package tk.glucodata.ui.journal

import android.content.Context
import android.graphics.Bitmap

internal const val UNKNOWN_VESSEL = "unknown"

internal data class MealResult(
    val vessel: String,
    val lines: List<MealLine>,
    val cloud: List<EstimatedFood> = emptyList(),
    val gemma: Boolean = false
) {
    // Cloud results carry no vessel. The correction prompt must still send a
    // valid one, or a reply that keeps it fails MealPlate.checked().
    val plate get() = MealPlate(vessel.ifBlank { UNKNOWN_VESSEL }, lines.map { it.item })
    fun revised(rows: List<MealLine>) = copy(lines = rows, cloud = emptyList())
}

internal suspend fun analyzeLocal(
    context: Context, frames: List<Bitmap>, session: GemmaSession?,
    prior: MealPlate? = null, hint: String? = null, download: Boolean = false,
    views: List<MealView> = emptyList(), description: String = ""
): MealResult? {
    val prompt = componentPrompt(prior, hint, views, description)
    val plate = if (session != null) session.run(frames, prompt) else {
        MealEngine(context.applicationContext, gemma = false).use { it.run(frames, prompt, download) }
    } ?: return null
    val catalog = MealCatalog.get(context)
    val rows = plate.items.map { catalog.ground(it) }.toMutableList()
    for (part in description.split(',')) {
        val (index, item) = dryCorrection(part, rows) ?: continue
        rows[index] = catalog.ground(item).copy(edited = true)
    }
    return MealResult(plate.vessel, rows, gemma = session != null)
}

internal fun MealResult.applyPatch(patch: MealResult): MealResult {
    val rows = lines.toMutableList()
    val seen = mutableSetOf<String>()
    for (change in patch.lines) {
        val label = change.item.name.trim()
        val name = label.removePrefix("+").trim()
        require(name.isNotEmpty() && seen.add(name.lowercase()))
        val matches = rows.indices.filter { rows[it].item.name.trim().equals(name, true) }
        if (label.startsWith("+")) {
            require(matches.isEmpty() && rows.size < 12)
            rows.add(change.copy(item = change.item.copy(name = name)))
        } else {
            val index = requireNotNull(matches.singleOrNull())
            val old = rows[index]
            if (!old.edited && old.item != change.item) rows[index] = change
        }
    }
    val nextVessel = patch.vessel.takeIf { it.isNotBlank() && it != UNKNOWN_VESSEL } ?: vessel
    require(rows != lines || nextVessel != vessel)
    return revised(rows).copy(vessel = nextVessel)
}

internal suspend fun reviseMeal(
    context: Context, result: MealResult, hint: String, gemma: GemmaSession? = null
): MealResult {
    var meal = result
    val details = mutableListOf<String>()
    for (part in hint.split(',')) {
        if (part.isBlank()) continue
        val correction = dryCorrection(part, meal.lines)
        if (correction == null) {
            details.add(part.trim())
            continue
        }
        val (index, item) = correction
        val row = MealCatalog.get(context).ground(item)
        require(row.selected != null)
        val rows = meal.lines.toMutableList()
        rows[index] = row.copy(edited = true)
        meal = meal.revised(rows)
    }
    if (details.isEmpty()) return meal
    val session = if (meal.gemma) requireNotNull(gemma) else null
    val patch = analyzeLocal(context, emptyList(), session, meal.plate, details.joinToString(", "))
        ?: throw NanoUnavailable()
    return meal.applyPatch(patch)
}
