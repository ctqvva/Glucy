package tk.glucodata.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.logic.TrendEngine

/** Delta settings affect the number only. Every row uses the same trend as the header. */
class ReadingRowArrowBasisTests {

    private val nowMillis = 1_700_000_000_000L
    private val minute = 60_000L

    /** Oldest-first, as the pipeline hands history over. */
    private fun history(vararg valuesNewestLast: Pair<Long, Float>): List<GlucosePoint> =
        valuesNewestLast.map { (minutesAgo, value) ->
            GlucosePoint(value = value, time = "", timestamp = nowMillis - minutesAgo * minute)
        }.sortedBy { it.timestamp }

    /** The field case: a fall that the 20-minute regression still reads as a climb. */
    @Test
    fun aSingleFallingIntervalChangesTheDeltaButKeepsTheSameArrowAsTheHeader() {
        // Climbed for a quarter of an hour, then turned: the regression is still positive
        // while the last five minutes are clearly down.
        val points = history(
            20L to 200f, 15L to 220f, 10L to 240f, 5L to 256f, 0L to 235f,
        )
        val deltas = readingDeltas(listOf(nowMillis), points, isMmol = false, deltaIntervalMinutes = 5)

        val delta = deltas.single()
        assertTrue("the row states a fall", delta!!.text.startsWith("−"))
        // Same movement as a rate: 21 mg/dL down over five minutes.
        assertEquals(-21f / 5f, delta.rateMgdlPerMinute, 0.001f)

        val shown = readingArrowTrend(points.last(), buildTrendHistory(points), 0, false)
        assertEquals(TrendEngine.calculateTrend(points, false, false), shown)
        assertTrue(shown.velocity > 0.5f)
    }

    @Test
    fun dashboardAndHistoryUseTheSameTurnWithoutLookingAheadOrMixingSensors() {
        val points = history(
            20L to 100f, 15L to 110f, 10L to 120f, 5L to 110f, 0L to 100f
        ).map { it.copy(sensorSerial = "A") }
        val point = points.last()
        val mixed = (points + point.copy(value = 180f, timestamp = nowMillis - minute, sensorSerial = "B") +
            point.copy(value = 135f, timestamp = nowMillis + minute)).sortedBy { it.timestamp }
        val dashboard = readingArrowTrend(point, buildTrendHistory(mixed), 0, false)
        val historyRow = readingArrowTrend(point, rowTrendHistory(mixed, nowMillis), 0, false)
        assertEquals(-2f, dashboard.velocity, 0f)
        assertEquals(TrendEngine.TrendState.DoubleDown, dashboard.state)
        assertEquals(dashboard, historyRow)
        assertEquals(TrendEngine.calculateTrend(points, false, false).noiseLevel, dashboard.noiseLevel, 0f)
    }

    @Test
    fun sharedRowsFollowTheSelectedTimelineWithoutBorrowingOtherSensors() {
        for (serial in listOf("__imported_csv__", "imported", "unknown")) {
            val before = GlucosePoint(100f, "", nowMillis - 5 * minute, sensorSerial = "A")
            val filler = before.copy(value = 110f, timestamp = nowMillis, sensorSerial = serial)
            val other = before.copy(value = 190f, timestamp = nowMillis - minute, sensorSerial = "B")
            val later = other.copy(timestamp = nowMillis + minute)
            val window = listOf(later, filler, other, before)
            assertEquals(2f, readingArrowTrend(filler, window, 0, false, "A").velocity, 0.001f)
            assertEquals(2f, readingArrowTrend(filler, listOf(before, filler, later), 0, false).velocity, 0.001f)
        }
    }

    @Test
    fun aSharedGapFillerStillCountsTowardAConfirmedTurn() {
        val points = history(
            20L to 100f, 15L to 110f, 10L to 120f, 5L to 110f, 0L to 100f
        ).mapIndexed { i, point -> point.copy(sensorSerial = if (i == 2) "unknown" else "A") }
        assertEquals(-2f, readingArrowTrend(points.last(), points, 0, false).velocity, 0f)
    }

    @Test
    fun historyUsesTheSameSmoothedTailAsDashboardOnlyWhereItCoversTheReading() {
        val points = history(20L to 100f, 15L to 110f, 10L to 120f, 5L to 110f, 0L to 100f)
        val evaluated = points.map { it.copy(value = 110f) }
        val stored = rowTrendHistory(points, nowMillis)
        val point = points.last()
        val window = evaluatedTrendHistory(point, evaluated, stored)
        assertEquals(readingArrowTrend(point, buildTrendHistory(evaluated), 0, false),
            readingArrowTrend(point, window, 0, false))
        assertEquals(stored, evaluatedTrendHistory(point, evaluated.drop(1), stored))
        assertEquals(stored, evaluatedTrendHistory(point, evaluated.dropLast(1), stored))
    }

    @Test
    fun theRateIsMilligramsPerMinuteWhateverTheScreenShows() {
        // 1.1 mmol/L over five minutes is 19.8 mg/dL over five minutes.
        val points = history(5L to 8.0f, 0L to 9.1f)

        val mmol = readingDeltas(listOf(nowMillis), points, isMmol = true, deltaIntervalMinutes = 5).single()

        assertEquals(1.1f * tk.glucodata.ui.util.GlucoseFormatter.MGDL_PER_MMOL / 5f, mmol!!.rateMgdlPerMinute, 0.05f)
        assertTrue("the text stays in the unit on screen", mmol.text.contains("1"))
    }

    /** A one-minute interval is a rate over one minute, not over five. */
    @Test
    fun theIntervalSettingIsPartOfTheRate() {
        val points = history(2L to 100f, 1L to 104f, 0L to 108f)

        val perMinute = readingDeltas(listOf(nowMillis), points, isMmol = false, deltaIntervalMinutes = 1).single()

        assertEquals(4f, perMinute!!.rateMgdlPerMinute, 0.001f)
    }

    /** The texts are the same ones as before; only their source is now shared. */
    @Test
    fun theTextsAreUnchangedByCarryingARate() {
        val points = history(20L to 200f, 15L to 220f, 10L to 240f, 5L to 256f, 0L to 235f)
        val anchors = listOf(nowMillis, nowMillis - 5 * minute, nowMillis - 10 * minute)

        val texts = readingDeltaTexts(anchors, points, isMmol = false, deltaIntervalMinutes = 5)
        val fromDeltas = readingDeltas(anchors, points, isMmol = false, deltaIntervalMinutes = 5).map { it?.text }

        assertEquals(texts, fromDeltas)
    }
}
