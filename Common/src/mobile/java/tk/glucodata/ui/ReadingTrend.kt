package tk.glucodata.ui

import tk.glucodata.DisplayTrendSource
import tk.glucodata.FiveMinuteArrow
import tk.glucodata.SensorIdentity
import tk.glucodata.logic.TrendEngine

/** The arrow describes the sensor's trend ending at this reading, regardless of delta settings. */
internal fun readingArrowTrend(
    point: GlucosePoint,
    history: List<GlucosePoint>,
    viewMode: Int,
    isMmol: Boolean,
    sensorId: String? = null
): TrendEngine.TrendResult {
    val cutoff = point.timestamp - DisplayTrendSource.TREND_WINDOW_MS
    // An imported row fills a hole in the selected timeline. Without a selection,
    // follow the preceding run, never a later reading or two different sensors.
    val owner = SensorIdentity.historyOwner(point.sensorSerial)
        ?: SensorIdentity.historyOwner(sensorId)
        ?: history.asSequence()
            .filter { it.timestamp in cutoff..point.timestamp && SensorIdentity.historyOwner(it.sensorSerial) != null }
            .maxByOrNull { it.timestamp }?.sensorSerial
    val window = history.filter {
        if (it.timestamp !in cutoff..point.timestamp) return@filter false
        val id = SensorIdentity.historyOwner(it.sensorSerial)
        id == null || id == owner || (owner != null && SensorIdentity.matches(id, owner))
    }
    val useRaw = viewMode == 1 || viewMode == 3
    val trend = TrendEngine.calculateTrend(window, useRaw, isMmol)
    return trend.withArrowRate(FiveMinuteArrow.uiRate(window, useRaw, isMmol, trend.velocity))
}

internal fun TrendEngine.TrendResult.withArrowRate(rate: Float): TrendEngine.TrendResult =
    if (!rate.isFinite() || rate == velocity) this
    else copy(state = TrendEngine.stateFor(rate), velocity = rate)

/** The dashboard's processed tail is bounded. Older history must retain its own full window. */
internal fun evaluatedTrendHistory(
    point: GlucosePoint,
    evaluated: List<GlucosePoint>,
    stored: List<GlucosePoint>
): List<GlucosePoint> {
    val first = evaluated.firstOrNull() ?: return stored
    val needed = maxOf(point.timestamp - DisplayTrendSource.TREND_WINDOW_MS, stored.lastOrNull()?.timestamp ?: point.timestamp)
    if (first.timestamp > needed) return stored
    val window = rowTrendHistory(evaluated, point.timestamp)
    return if (window.firstOrNull()?.timestamp == point.timestamp) window else stored
}
