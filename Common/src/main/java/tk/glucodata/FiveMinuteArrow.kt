package tk.glucodata

import tk.glucodata.ui.util.GlucoseFormatter
import kotlin.math.abs
import kotlin.math.sign

/**
 * Display only. The regression remains the rate used by alerts, projections and exchange.
 * Four consecutive five-minute intervals let us compare two steps before a turn with
 * two after it. A single spike on a straight line cannot satisfy both pairs.
 */
internal object FiveMinuteArrow {
    @JvmStatic
    fun rate(points: List<GlucosePoint>, useRaw: Boolean, isMmol: Boolean, regression: Float): Float =
        rate(points, isMmol, regression, { it.timestamp }, { it.sensorSerial }, { if (useRaw) it.rawValue else it.value })

    fun uiRate(points: List<tk.glucodata.ui.GlucosePoint>, useRaw: Boolean, isMmol: Boolean, regression: Float): Float =
        rate(points, isMmol, regression, { it.timestamp }, { it.sensorSerial }, { if (useRaw) it.rawValue else it.value })

    private inline fun <T> rate(
        points: List<T>, isMmol: Boolean, regression: Float,
        time: (T) -> Long, serial: (T) -> String?, value: (T) -> Float
    ): Float {
        if (points.size < 5 || !regression.isFinite()) return regression
        val ascending = time(points.first()) < time(points.last())
        var older = points[if (ascending) points.size - 5 else 4]
        var sensor = SensorIdentity.historyOwner(serial(older))
        var previous = value(older)
        if (!GlucoseValuePlausibility.isPlausibleDisplayValue(previous, isMmol)) return regression
        val factor = if (isMmol) GlucoseFormatter.MGDL_PER_MMOL else 1f
        var direction = 0f
        var before = Float.POSITIVE_INFINITY
        var after = Float.NEGATIVE_INFINITY
        for (i in 0..3) {
            val newer = points[if (ascending) points.size - 4 + i else 3 - i]
            val gap = time(newer) - time(older)
            // Allow timestamp jitter, never bridge a missing five-minute sample.
            if (gap !in 270_000L..330_000L) return regression
            val id = SensorIdentity.historyOwner(serial(newer))
            if (sensor == null) sensor = id
            if (id != null && id != sensor && !SensorIdentity.matches(id, sensor)) return regression
            val current = value(newer)
            if (!GlucoseValuePlausibility.isPlausibleDisplayValue(current, isMmol)) return regression
            val slope = (current - previous) * factor / (gap / 60_000f)
            if (abs(slope) > 20f) return regression // Same discontinuity guard as TrendEngine.
            if (i == 0) direction = sign(slope)
            if (i < 2) before = minOf(before, direction * slope)
            else after = maxOf(after, direction * slope)
            previous = current
            older = newer
        }
        // In the original direction's frame, the smaller old slope and larger new
        // slope are the weakest evidence for a turn. Require both intervals to agree.
        return when {
            before > 1f && after < -1f -> direction * after
            before > 1.5f && after <= TrendArrowAngle.FLAT_BELOW_RATE &&
                direction * regression > TrendArrowAngle.FLAT_BELOW_RATE -> 0f
            else -> regression
        }
    }
}
