package tk.glucodata

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.logic.TrendEngine
import tk.glucodata.logic.TrendEngineVelocityProvider
import tk.glucodata.ui.util.GlucoseFormatter

class FiveMinuteArrowTests {
    private val now = 1_700_000_000_000L
    private fun series(vararg values: Int, step: Long = 300_000L) = values.mapIndexed { i, value ->
        GlucosePoint(now - (values.lastIndex - i) * step, value.toFloat()).apply { sensorSerial = "A" }
    }

    private fun arrow(points: List<GlucosePoint>, base: Float = 0.9f) =
        FiveMinuteArrow.rate(points, false, false, base)

    @Test fun confirmedReversalUsesTheMoreConservativeRecentSlopeInBothDirections() {
        val points = series(100, 110, 120, 110, 102)
        assertEquals(-1.6f, arrow(points), 0.001f)
        assertEquals(-1.6f, arrow(points.reversed()), 0.001f)
        assertEquals(1.6f, arrow(series(120, 110, 100, 110, 118), -0.9f), 0.001f)
        assertEquals(0f, arrow(series(100, 110, 120, 110, 105)), 0f)
        assertEquals(0.9f, arrow(series(100, 105, 115, 105, 95)), 0f)
    }

    @Test fun slowdownOnlyFlattensARegressionStillPointingTheOldWay() {
        assertEquals(0f, arrow(series(100, 110, 120, 122, 121)), 0f)
        assertEquals(0f, arrow(series(120, 110, 100, 98, 99), -0.9f), 0f)
        assertEquals(-0.9f, arrow(series(100, 110, 120, 122, 121), -0.9f), 0f)
        assertEquals(0.9f, arrow(series(100, 110, 120, 123, 122)), 0f)
    }

    @Test fun isolatedNoiseAndSingleTurnsKeepTheRegression() {
        for (i in 0..4) for (shift in listOf(-25f, 25f)) {
            val points = series(100, 110, 120, 130, 140)
            points[i].value += shift
            val base = TrendEngine.calculateTrend(points, false, false).velocity
            assertEquals(base, arrow(points, base), 0f)
        }
        assertEquals(0.9f, arrow(series(100, 110, 120, 130, 125)), 0f)
    }

    @Test fun onlyConsecutiveFiveMinuteMeasurementsFromOneLaneCanConfirm() {
        fun turn() = series(100, 110, 120, 110, 100)
        for (points in listOf(
            turn().drop(1), series(100, 110, 120, 110, 100, step = 60_000L),
            turn().also { it.last().timestamp += 300_000L },
            turn().also { it[1].timestamp = it[2].timestamp },
            turn().also { it[1].value = Float.NaN },
            turn().also { it[2].sensorSerial = "B" },
            series(100, 110, 230, 220, 210)
        )) assertEquals(0.9f, arrow(points), 0f)
        val raw = turn().onEach { it.rawValue = it.value / GlucoseFormatter.MGDL_PER_MMOL; it.value = 6f }
        assertEquals(-2f, FiveMinuteArrow.rate(raw, true, true, 0.9f), 0.001f)
        assertEquals(0.9f, FiveMinuteArrow.rate(raw, false, true, 0.9f), 0f)
        raw[1].rawValue = 0f
        assertEquals(0.9f, FiveMinuteArrow.rate(raw, true, true, 0.9f), 0f)
    }

    @Test fun sharedHistoryCannotHideASensorChange() {
        val points = series(100, 110, 120, 110, 100)
        points[2].sensorSerial = "imported"
        assertEquals(-2f, arrow(points), 0f)
        points[3].sensorSerial = "B"
        assertEquals(0.9f, arrow(points), 0f)
    }

    @Test fun snapshotAndWearRowsAgreeWithoutChangingTheEvaluationRate() {
        TrendAccess.register(TrendEngineVelocityProvider)
        val points = series(100, 110, 120, 110, 100)
        val snapshot = CurrentDisplaySource.resolveReading(
            current = null, recentPoints = points, historyStart = points.first().timestamp,
            viewMode = 0, isMmol = false, smoothingMode = CurrentDisplaySource.MEASURED,
            sensorId = "A", nowMillis = now
        )!!.snapshot
        val regression = TrendEngine.calculateTrend(points, false, false).velocity
        assertTrue(regression in -0.5f..0.5f)
        assertEquals(regression, snapshot.rate, 0f)
        assertEquals(-2f, snapshot.arrowRate, 0f)
        val rows = TrendWindows.velocities(points, points.takeLast(2), false, false)
        assertEquals(snapshot.arrowRate, rows.getValue(now), 0f)
        assertTrue(rows.getValue(now - 300_000L) > 0f)
    }
}
