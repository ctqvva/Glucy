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
    isMmol: Boolean
): TrendEngine.TrendResult {
    val cutoff = point.timestamp - DisplayTrendSource.TREND_WINDOW_MS
    val owner = point.sensorSerial
    val window = history.filter {
        it.timestamp in cutoff..point.timestamp && (it.sensorSerial == owner ||
            (!owner.isNullOrBlank() && SensorIdentity.matches(it.sensorSerial, owner)))
    }
    val useRaw = viewMode == 1 || viewMode == 3
    val trend = TrendEngine.calculateTrend(window, useRaw, isMmol)
    return trend.withArrowRate(FiveMinuteArrow.uiRate(window, useRaw, isMmol, trend.velocity))
}

internal fun TrendEngine.TrendResult.withArrowRate(rate: Float): TrendEngine.TrendResult =
    if (!rate.isFinite() || rate == velocity) this
    else copy(state = TrendEngine.stateFor(rate), velocity = rate)
