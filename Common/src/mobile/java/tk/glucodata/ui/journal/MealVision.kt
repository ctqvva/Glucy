package tk.glucodata.ui.journal

import android.content.Context
import android.graphics.Bitmap
import com.google.mlkit.genai.common.FeatureStatus
import com.google.mlkit.genai.embedding.Content
import com.google.mlkit.genai.embedding.EmbeddingGeneration
import com.google.mlkit.genai.embedding.EmbeddingRequest
import com.google.mlkit.genai.embedding.ImagePart
import com.google.mlkit.genai.embedding.Modality
import com.google.mlkit.genai.embedding.TextPart
import java.util.Locale
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import tk.glucodata.data.food.CommonFoods

// These competing labels can veto food suggestions but are never sent to the VLM.
private val controls = setOf("non-food object", "mixed meal", "several different foods")

// Only used by the serial :ml worker. Cache fixed labels, never a photo or its embedding.
private var signature: String? = null
private val prototypes = mutableMapOf<String, FloatArray>()

internal fun visualCandidates(image: FloatArray, labels: Map<String, FloatArray>): List<String> {
    fun dot(a: FloatArray, b: FloatArray) = a.indices.sumOf { (a[it] * b[it]).toDouble() }
    val norm = dot(image, image)
    val scores = labels.mapValues { (_, v) ->
        if (v.size != image.size) return emptyList()
        val score = dot(image, v) / sqrt(norm * dot(v, v))
        if (!score.isFinite()) return emptyList()
        score
    }
    val baseline = controls.mapNotNull(scores::get).maxOrNull()?.coerceAtLeast(0.0) ?: 0.0
    val ranked = scores.entries.filter { it.value > baseline }.sortedByDescending { it.value }
    if (ranked.size < 2 || ranked[0].value == ranked[1].value) return emptyList()
    return ranked.take(3).map { it.key }
}

internal suspend fun visualMealHints(context: Context, frame: Bitmap): String = try {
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
            // Only compare against the complete vocabulary. A timeout must not
            // favor the items at the beginning of the table.
            val names = CommonFoods.get(context, Locale.ENGLISH).pieceNames()
            if (names.size < 2) return@withTimeoutOrNull null
            for (label in controls + names) {
                currentCoroutineContext().ensureActive()
                prototypes.getOrPut(label) {
                    val text = TextPart("A photo of $label")
                    model.generateEmbedding(EmbeddingRequest(Content(listOf(text)))).embedding.vector
                }
            }
            val candidates = visualCandidates(image, prototypes)
            if (candidates.isEmpty()) "" else
                "\nPossible alternatives for the center object, best match first: ${candidates.joinToString(" or ")}. " +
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
