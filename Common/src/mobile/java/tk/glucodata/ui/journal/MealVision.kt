package tk.glucodata.ui.journal

import android.graphics.Bitmap
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.embedding.Content
import com.google.mlkit.genai.embedding.EmbeddingGeneration
import com.google.mlkit.genai.embedding.EmbeddingRequest
import com.google.mlkit.genai.embedding.ImagePart
import com.google.mlkit.genai.embedding.Modality
import com.google.mlkit.genai.embedding.TextPart
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

// A small contrast set for commonly confused produce. A mixed scene or a non-food
// match abstains. Never use these scores to select a catalog entry or set a weight.
private val controls = listOf("non-food object", "mixed meal", "several different foods")
private val produce = listOf("mandarin or tangerine", "orange fruit", "lemon", "grapefruit",
    "apple", "pear", "peach", "banana", "cucumber", "zucchini", "tomato", "bell pepper")

// Only used by the serial :ml worker. Cache fixed labels, never a photo or its embedding.
private var signature: String? = null
private val prototypes = mutableMapOf<String, FloatArray>()

internal fun visualCandidates(image: FloatArray, labels: Map<String, FloatArray>): List<String> {
    fun dot(a: FloatArray, b: FloatArray) = a.indices.sumOf { (a[it] * b[it]).toDouble() }
    val norm = dot(image, image)
    val ranked = labels.mapNotNull { (label, v) ->
        if (v.size != image.size) return@mapNotNull null
        val score = dot(image, v) / sqrt(norm * dot(v, v))
        if (score.isFinite() && score > 0) label to score else null
    }.sortedByDescending { it.second }
    val top = ranked.firstOrNull() ?: return emptyList()
    if (top.first in controls || ranked.getOrNull(1)?.second == top.second) return emptyList()
    return ranked.take(3).takeWhile { it.first in produce }.map { it.first }
}

internal suspend fun visualMealHints(frame: Bitmap): String = try {
    withTimeoutOrNull(1500) {
        val models = EmbeddingGeneration.getEmbeddingModels()
        try {
            val model = models.firstOrNull {
                it.checkStatus() == FeatureStatus.AVAILABLE &&
                    it.getMetadata()?.supportedModalities?.containsAll(listOf(Modality.IMAGE, Modality.TEXT)) == true
            } ?: return@withTimeoutOrNull null
            val key = model.getModelSignature()
            if (signature != key) {
                prototypes.clear()
                signature = key
            }
            val edge = minOf(frame.width, frame.height)
            val crop = Bitmap.createBitmap(frame, (frame.width - edge) / 2, (frame.height - edge) / 2, edge, edge)
            val image = ImagePart(crop).use {
                model.generateEmbedding(EmbeddingRequest(Content(listOf(it)))).embedding.vector
            }
            for (label in controls + produce) {
                prototypes.getOrPut(label) {
                    val text = TextPart("A photo of a $label")
                    model.generateEmbedding(EmbeddingRequest(Content(listOf(text)))).embedding.vector
                }
            }
            val candidates = visualCandidates(image, prototypes)
            if (candidates.isEmpty()) "" else
                "\nPossible alternatives for the center object, best match first: ${candidates.joinToString()}. " +
                    "Verify visually. They are alternatives, not extra ingredients. Ignore if none fits."
        } finally {
            models.forEach { it.close() }
        }
    }.orEmpty()
} catch (_: LinkageError) {
    ""
} catch (_: java.util.ServiceConfigurationError) {
    ""
} catch (_: Exception) {
    currentCoroutineContext().ensureActive()
    ""
}

// When there is no image embedder, describe only the silhouette. Neither the
// colour nor a leaf establishes the species, and a close-up supplies no scale.
internal fun citrusClues(frame: Bitmap): String {
    val size = minOf(frame.width, frame.height)
    if (size < 64) return ""
    val sample = Bitmap.createScaledBitmap(frame, 96 * frame.width / size, 96 * frame.height / size, true)
    val pixels = IntArray(96 * 96)
    sample.getPixels(pixels, 0, 96, (sample.width - 96) / 2, (sample.height - 96) / 2, 96, 96)
    val rows = IntArray(96)
    val cols = IntArray(96)
    for ((i, pixel) in pixels.withIndex()) {
        val r = pixel shr 16 and 255
        val g = pixel shr 8 and 255
        val b = pixel and 255
        if (r > 100 && g in r / 4..r * 4 / 5 && b < g * 3 / 5) {
            rows[i / 96]++
            cols[i % 96]++
        }
    }
    // Discard isolated pixels and reject clipped, hollow or rectangular patches.
    val left = cols.indexOfFirst { it >= 6 }
    val right = cols.indexOfLast { it >= 6 }
    val top = rows.indexOfFirst { it >= 6 }
    val bottom = rows.indexOfLast { it >= 6 }
    if (left < 2 || top < 2 || right > 93 || bottom > 93) return ""
    if (48 !in left..right || 48 !in top..bottom) return ""
    val width = right - left + 1
    val height = bottom - top + 1
    if (minOf(width, height) < 20 || width.toFloat() / height !in 0.8f..1.45f) return ""
    if (rows.sum().toFloat() / (width * height) !in 0.52f..0.88f) return ""
    var green = 0
    for (y in maxOf(0, top - height / 3)..top + height / 4) {
        for (x in left..right) {
            val color = pixels[y * 96 + x]
            val g = color shr 8 and 255
            if (g > 24 && g > (color shr 16 and 255) && g > (color and 255) * 1.25) green++
        }
    }
    val flattened = width > height * 1.1
    val leafy = green > width * height / 100
    if (!flattened && !leafy) return ""
    val cue = if (leafy) "green near the top, possibly a leafy stem" else "a flattened profile"
    return "\nVisual candidate for the center object: mandarin (tangerine), based on $cue. Check the fine dimpled peel and size against an orange. Ignore this candidate if inconsistent. Estimate the edible portion only."
}
