package tk.glucodata.data.calibration

import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs
import tk.glucodata.GlucoseValuePlausibility
import tk.glucodata.data.calibration.JournalCalibrationPolicy.SensorLanes
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.util.GlucoseFormatter

internal data class ReminderSettings(
    val enabled: Boolean = false,
    val hours: Int = 24,
    val limited: Boolean = true,
    val start: Int = 8 * 60,
    val end: Int = 20 * 60,
) {
    fun due(now: Long, lastCalibration: Long?, lastReminder: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (!enabled || (hours != 12 && hours != 24)) return false
        if (lastCalibration != null && now - lastCalibration < hours * 3_600_000L) return false
        val local = Instant.ofEpochMilli(now).atZone(zone)
        // Swiping away or ignoring the notification dismisses it for the day.
        // Also avoid a second prompt just after midnight in an overnight window.
        if (lastReminder > 0 && (now - lastReminder < 12 * 3_600_000L ||
                Instant.ofEpochMilli(lastReminder).atZone(zone).toLocalDate() == local.toLocalDate())
        ) return false
        val minute = local.hour * 60 + local.minute
        return !limited || if (start <= end) minute in start until end else minute >= start || minute < end
    }
}

internal object CalibrationReminderPolicy {
    const val MINUTE = 60_000L
    const val MAX_AGE = 5 * MINUTE
    const val RECOVERY = 60 * MINUTE
    private const val MAX_GAP = 6 * MINUTE
    const val LOOKBACK = JournalCalibrationPolicy.STABILITY_WINDOW_MS + MAX_GAP

    fun conflicts(type: JournalEntryType, timestamp: Long, durationMinutes: Int?, now: Long): Boolean {
        // Carbs cover both meals and logged low treatments. Do not prompt for
        // another stick while a recent reading is awaiting reconciliation.
        val end = when (type) {
            JournalEntryType.ACTIVITY -> timestamp + (durationMinutes ?: 0).coerceAtLeast(0) * MINUTE
            JournalEntryType.CARBS, JournalEntryType.FINGERSTICK -> timestamp
            else -> return false
        }
        return timestamp <= now && now - end < RECOVERY
    }

    /** Ordered, same-sensor stock samples. Room stores the live timestamp at
     * second precision. Its copy must not hide a jump since the previous sample. */
    fun stable(history: List<SensorLanes>, live: SensorLanes, rawMode: Boolean, isMmol: Boolean): Boolean {
        if (history.any { it.timestamp > live.timestamp }) return false
        val samples = history.filter { it.timestamp / 1000 < live.timestamp / 1000 } + live
        val start = samples.indexOfLast { it.timestamp <= live.timestamp - JournalCalibrationPolicy.STABILITY_WINDOW_MS }
        if (start < 0) return false
        val window = samples.drop(start)
        if (window.zipWithNext().any { (a, b) -> b.timestamp - a.timestamp !in 1L..MAX_GAP }) return false
        fun present(value: Float) = value.isFinite() && value > 0f
        val scale = if (isMmol) GlucoseFormatter.MGDL_PER_MMOL else 1f
        fun flat(lane: (SensorLanes) -> Float): Boolean {
            if (window.any { !GlucoseValuePlausibility.isPlausibleMgdl(lane(it) * scale) }) return false
            val previous = window[window.lastIndex - 1]
            val delta = abs(lane(live) - lane(previous)) * scale
            if (delta / ((live.timestamp - previous.timestamp) / 60_000f) >=
                JournalCalibrationPolicy.STABILITY_MAX_SLOPE_MGDL_PER_MIN
            ) return false
            // Include the boundary sample even when sensor cadence straddles 15 min.
            return JournalCalibrationPolicy.isStableAt(window, live.timestamp, isMmol, LOOKBACK, lane) &&
                JournalCalibrationPolicy.isStableAt(window, live.timestamp, isMmol, laneValue = lane)
        }
        if (!present(if (rawMode) live.rawValue else live.autoValue)) return false
        return (!present(live.autoValue) || flat(SensorLanes::autoValue)) &&
            (!present(live.rawValue) || flat(SensorLanes::rawValue))
    }
}
