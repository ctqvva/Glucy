package tk.glucodata

import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Exceptional stock, not an ordinary glucose triple. The legacy sync predicate
 * intentionally protects storage and exchange from invalid glucose-shaped data.
 * A driver-accepted stock reading can nevertheless be below that predicate
 * while its separately calibrated value is valid. Both facts travel together.
 *
 * The resolved lane supplied here is a calibration result in mg/dL **before**
 * display smoothing; it is not raw current, a measurement, or an ownership
 * receipt. Consumers must match the selected source's exact clinical profile
 * and use the measured stock for subsequent calibration. No ordinary legacy
 * reader should receive these bytes as a stock triple.
 */
internal object QualifiedSourceStock {
    const val CAPABILITY = "qualified-source-stock-1"
    // Intentionally dormant until both source directions, profile-bound live
    // callbacks, and all receiver/alert regressions are verified end to end.
    const val ENABLED = false
    private const val VERSION = 1
    private const val DIGEST_BYTES = 32
    private const val MAX_SENSOR_BYTES = 255
    private const val MAX_ROWS = 360
    private const val ROW_BYTES = 16
    private const val FIXED_BYTES = 1 + 1 + 2 + DIGEST_BYTES

    data class Sample(
        val timestampMs: Long,
        val stockMgdl10: Int,
        val resolvedMgdl10: Int,
    ) {
        val stockMgdl: Float get() = stockMgdl10 / 10f
        val resolvedMgdl: Float get() = resolvedMgdl10 / 10f
    }

    class Batch(
        val sensorId: String,
        val profile: ByteArray,
        val samples: List<Sample>,
    )

    /** Only the known positive stock band of the audited source class is extended.
     * This is not a new general storage gate and cannot establish source provenance.
     */
    fun stockInQualifiedBand(stockMgdl: Float): Boolean =
        stockMgdl.isFinite() && stockMgdl >= 10f && stockMgdl < 20f

    /** This identity does not renew simply because a phone sends its CAL again.
     * Keep the exact downstream profile in the digest too; a reconstructed or
     * unrelated display-anchor set must not attest the same sample.
     */
    fun profileIdentity(payload: WearCalibrationPayload): ByteArray? {
        if (payload.valuesPrecalibrated || payload.overwriteSensorValues ||
            payload.autoIntegratedByDriver || payload.auto.anchorsMgdl.isEmpty() ||
            payload.mirrorProfileJson.isNullOrBlank()
        ) return null
        return runCatching {
            // The address/lane is authenticated and bound separately. The same
            // profile imported by a Clone follower may use its local canonical
            // alias or JSON key order. Preserve *all* clinical settings/anchors;
            // only transport revision, creation stamp and sensor spelling can
            // be different for the same clinical profile.
            val json = org.json.JSONObject(payload.mirrorProfileJson)
            json.remove("sensorId")
            json.remove("createdAt")
            json.remove("revision")
            json.optJSONArray("calibrations")?.let { points ->
                for (i in 0 until points.length()) points.optJSONObject(i)?.remove("sensorId")
            }
            MessageDigest.getInstance("SHA-256").digest(
                WearCalibrationPayload.encode(payload.copy(
                    sensorId = "qualified-source-profile", revision = 0L,
                    mirrorProfileJson = canonicalJson(json),
                ))
            )
        }.getOrNull()
    }

    private fun canonicalJson(value: Any?): String = when (value) {
        is org.json.JSONObject -> value.keys().asSequence().sorted().joinToString(",", "{", "}") { key ->
            org.json.JSONObject.quote(key) + ":" + canonicalJson(value.get(key))
        }
        is org.json.JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonicalJson(value.get(it)) }
        null, org.json.JSONObject.NULL -> "null"
        is Number -> org.json.JSONObject.numberToString(value)
        is Boolean -> value.toString()
        else -> org.json.JSONObject.quote(value.toString())
    }

    fun sameProfile(a: ByteArray, b: ByteArray?): Boolean =
        a.size == DIGEST_BYTES && b != null && b.size == DIGEST_BYTES && MessageDigest.isEqual(a, b)

    /**
     * Caller supplies already validated acceptance and durable source-row identity.
     * Integer millisecond timestamp is retained, never rounded into a BLE receipt.
     * The wire's stock is quantized to a tenth exactly as ordinary history sync.
     */
    fun qualify(
        timestampMs: Long,
        stockMgdl: Float,
        resolvedMgdl: Float,
        sourceVerified: Boolean,
    ): Sample? {
        if (!sourceVerified || !stockInQualifiedBand(stockMgdl) ||
            !GlucoseValuePlausibility.isPlausibleMgdl(resolvedMgdl)
        ) return null
        val sample = Sample(timestampMs, (stockMgdl * 10f).roundToInt(), (resolvedMgdl * 10f).roundToInt())
        return sample.takeIf(::valid)
    }

    /** Exact profile and same timestamp are required on every use. The proof
     * is the matched authenticated envelope + accepted store; this compares
     * the calibration calculation, not a second arbitrary live glucose value.
     */
    fun matchesResolved(
        sample: Sample,
        expectedProfile: ByteArray,
        currentProfile: ByteArray?,
        recomputedMgdl: Float,
    ): Boolean =
        valid(sample) && sameProfile(expectedProfile, currentProfile) &&
            GlucoseValuePlausibility.isPlausibleMgdl(recomputedMgdl) &&
            abs(recomputedMgdl - sample.resolvedMgdl) <= 0.0501f

    private fun valid(sample: Sample): Boolean =
        sample.timestampMs > 0L &&
            stockInQualifiedBand(sample.stockMgdl) &&
            GlucoseValuePlausibility.isPlausibleMgdl(sample.resolvedMgdl)

    fun encode(batch: Batch): ByteArray? {
        val serial = batch.sensorId.toByteArray(Charsets.UTF_8)
        if (!SensorIdentity.isUsableSensorId(batch.sensorId) ||
            serial.size !in 1..MAX_SENSOR_BYTES ||
            batch.profile.size != DIGEST_BYTES ||
            batch.samples.size !in 1..MAX_ROWS ||
            !batch.samples.all(::valid) ||
            batch.samples.zipWithNext().any { (a, b) -> a.timestampMs >= b.timestampMs }
        ) return null
        return ByteBuffer.allocate(FIXED_BYTES + serial.size + ROW_BYTES * batch.samples.size)
            .put(VERSION.toByte()).put(serial.size.toByte()).putShort(batch.samples.size.toShort())
            .put(batch.profile).put(serial).also { buf ->
                batch.samples.forEach { row ->
                    buf.putLong(row.timestampMs).putInt(row.stockMgdl10).putInt(row.resolvedMgdl10)
                }
            }.array()
    }

    fun decode(bytes: ByteArray?): Batch? = runCatching {
        if (bytes == null || bytes.size !in (FIXED_BYTES + 1 + ROW_BYTES)..
            (FIXED_BYTES + MAX_SENSOR_BYTES + MAX_ROWS * ROW_BYTES)
        ) return null
        val buf = ByteBuffer.wrap(bytes)
        if (buf.get().toInt() != VERSION) return null
        val serialBytes = buf.get().toInt() and 0xff
        val count = buf.short.toInt() and 0xffff
        if (serialBytes !in 1..MAX_SENSOR_BYTES || count !in 1..MAX_ROWS ||
            buf.remaining() != DIGEST_BYTES + serialBytes + count * ROW_BYTES
        ) return null
        val profile = ByteArray(DIGEST_BYTES).also(buf::get)
        val serial = ByteArray(serialBytes).also(buf::get).toString(Charsets.UTF_8)
        val rows = List(count) { Sample(buf.long, buf.int, buf.int) }
        val result = Batch(serial, profile, rows)
        result.takeIf { encode(it)?.contentEquals(bytes) == true }
    }.getOrNull()
}
