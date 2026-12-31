package tk.glucodata.warmup

import tk.glucodata.GlucoseReadingSource
import tk.glucodata.GlucoseValuePlausibility
import tk.glucodata.SensorIdentity
import tk.glucodata.logic.TrendEngine
import tk.glucodata.ui.GlucosePoint
import kotlin.math.abs

internal const val MINUTE_MS = 60_000L

/** Adaptive limits use the dashboard noise bands. The drivers still own measurement validity. */
internal enum class WarmupMode(val minimumMinutes: Int, val limitMinutes: Int, val samples: Int, val noiseLimit: Float) {
    LIGHT(5, 10, 4, 60f),
    BALANCED(7, 15, 5, 25f),
    FULL(15, 60, 5, 10f),
    VENDOR(0, 0, 0, 0f),
}

data class WarmupSession(
    val serial: String, val startMs: Long, val vendorDurationMs: Long,
    val aliases: Set<String> = setOf(serial),
) {
    internal fun durationMs(mode: WarmupMode): Long =
        if (mode == WarmupMode.VENDOR) vendorDurationMs else mode.limitMinutes * MINUTE_MS

    internal fun activeAt(mode: WarmupMode, nowMs: Long): Boolean =
        serial.isNotBlank() && startMs > 0 && nowMs - startMs in 0 until durationMs(mode)

    /**
     * Evaluate the recent live samples in mg/dL, independent of calibration, chart zoom
     * and display unit. Historical imports cannot advance the decision.
     */
    internal fun settled(mode: WarmupMode, history: List<GlucosePoint>, throughMs: Long): Boolean {
        if (mode == WarmupMode.VENDOR) return false
        val points = history.asSequence().filter {
            it.timestamp in startMs..throughMs && it.timestamp - startMs < durationMs(mode) &&
                it.source == GlucoseReadingSource.SENSOR && GlucoseValuePlausibility.isPlausibleMgdl(it.value) &&
                SensorIdentity.matches(it.sensorSerial, serial)
        }.sortedBy { it.timestamp }.distinctBy { it.timestamp }.toList()
        for (end in mode.samples..points.size) {
            val last = points[end - 1]
            if (last.timestamp - startMs < mode.minimumMinutes * MINUTE_MS) continue
            val window = points.subList(end - mode.samples, end)
            // A quadratic can fit a steep insertion ramp perfectly. Require sustained
            // coverage and a moderate slope as well as a genuinely measured residual.
            if (last.timestamp - window.first().timestamp < (mode.samples - 1) * MINUTE_MS * 3 / 4) continue
            if (window.zipWithNext().any { (a, b) -> b.timestamp - a.timestamp > 6 * MINUTE_MS }) continue
            val trend = TrendEngine.calculateTrend(window, isMmol = false)
            if (trend.noiseValid && trend.noiseSamples == mode.samples &&
                trend.noiseLevel < mode.noiseLimit && abs(trend.velocity) <= 3f
            ) return true
        }
        return false
    }
}
