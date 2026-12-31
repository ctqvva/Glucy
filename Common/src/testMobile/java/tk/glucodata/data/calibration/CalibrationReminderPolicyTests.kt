package tk.glucodata.data.calibration

import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.CurrentGlucoseSource
import tk.glucodata.GlucosePoint
import tk.glucodata.LiveReadingLanes
import tk.glucodata.data.calibration.CalibrationReminderPolicy.MINUTE
import tk.glucodata.data.calibration.CalibrationReminderPolicy.conflicts
import tk.glucodata.data.calibration.JournalCalibrationPolicy.SensorLanes
import tk.glucodata.data.journal.JournalEntryType
import tk.glucodata.ui.util.GlucoseFormatter

class CalibrationReminderPolicyTests {
    private val now = Instant.parse("2026-01-02T12:00:00Z").toEpochMilli()
    private val hour = 60 * MINUTE
    private val enabled = ReminderSettings(enabled = true)
    private fun ReminderSettings.dueAt(time: Long, calibration: Long? = null, reminder: Long = 0L) =
        due(time, calibration, reminder, ZoneOffset.UTC)

    @Test fun fewerReadingsUsesLiveValueAndRejectsMismatchedResolutions() {
        val sensor = "test-sensor"
        val live = CurrentGlucoseSource.Snapshot.of(
            LiveReadingLanes.stock(111f, Float.NaN), now, "", 0f, sensor, 0, 0, "incoming",
        )
        val history = (15 downTo 1).map { GlucosePoint(now - it * MINUTE, 110f) }
        fun resolve(incoming: Boolean) = requireNotNull(CurrentDisplaySource.resolveSnapshot(
            current = live, recentPoints = history, historyStart = history.first().timestamp,
            viewMode = 0, isMmol = false, sensorId = sensor, nowMillis = now,
            smoothingMode = CurrentDisplaySource.SmoothingMode(false, 0, true, collapseMinutes = 5),
            preferIncomingSample = incoming,
        ))
        val shown = resolve(false)
        assertTrue(shown.timeMillis < now)
        val current = resolve(true)
        val prompt = requireNotNull(CalibrationReminder.displayForReading(shown, now) { current })
        assertEquals(now, prompt.timeMillis)
        assertEquals(111f, prompt.primaryValue, 0f)
        assertEquals(current, CalibrationReminder.displayForReading(current, now) { error("already current") })
        assertNull(CalibrationReminder.displayForReading(shown, now) { shown })
        assertNull(CalibrationReminder.displayForReading(shown, now) { current.copy(sensorId = "other") })
        assertNull(CalibrationReminder.displayForReading(shown, now) { current.copy(isMmol = true) })
        assertNull(CalibrationReminder.displayForReading(shown, now) { current.copy(viewMode = 1) })
        assertNull(CalibrationReminder.displayForReading(current, now - 1) { error("newer reading") })
    }

    @Test fun optInAndCalibrationAge() {
        assertFalse(ReminderSettings().dueAt(now))
        assertTrue(enabled.dueAt(now))
        assertFalse(enabled.dueAt(now, now + 1))
        assertFalse(enabled.dueAt(now, now - 24 * hour + 1))
        assertTrue(enabled.dueAt(now, now - 24 * hour))
        assertTrue(enabled.copy(hours = 12).dueAt(now, now - 12 * hour))
        assertFalse(enabled.copy(hours = 12).dueAt(now, now - 12 * hour + 1))
    }

    @Test fun localWindowIncludesStartButExcludesEndAndSupportsOvernight() {
        assertFalse(enabled.dueAt(now - 4 * hour - 1))
        assertTrue(enabled.dueAt(now - 4 * hour))
        assertFalse(enabled.dueAt(now + 8 * hour))
        val overnight = enabled.copy(start = 22 * 60, end = 6 * 60)
        assertTrue(overnight.dueAt(now + 10 * hour))
        assertTrue(overnight.dueAt(now - 7 * hour))
        assertFalse(overnight.dueAt(now - 6 * hour))
        assertFalse(overnight.dueAt(now))
        assertTrue(overnight.copy(limited = false).dueAt(now))
    }

    @Test fun dismissUntilNextLocalDayEvenAcrossRestartAndNoMidnightDoublePrompt() {
        val allDay = enabled.copy(limited = false)
        assertFalse(allDay.dueAt(now + 10 * hour, reminder = now - 10 * hour))
        assertFalse(allDay.dueAt(now - 11 * hour, reminder = now - 13 * hour))
        assertTrue(allDay.dueAt(now, reminder = now - 24 * hour))
        assertFalse(allDay.dueAt(now, reminder = now + hour))
    }

    @Test fun contextIncludesOngoingExerciseAndRecoveryAfterExerciseOrCarbs() {
        assertTrue(conflicts(JournalEntryType.ACTIVITY, now - 3 * hour, 190, now))
        assertTrue(conflicts(JournalEntryType.ACTIVITY, now - 3 * hour, 121, now))
        assertFalse(conflicts(JournalEntryType.ACTIVITY, now - 3 * hour, 120, now))
        assertTrue(conflicts(JournalEntryType.CARBS, now - hour + 1, null, now))
        assertFalse(conflicts(JournalEntryType.CARBS, now - hour, null, now))
        assertTrue(conflicts(JournalEntryType.FINGERSTICK, now, null, now))
        assertFalse(conflicts(JournalEntryType.NOTE, now, null, now))
    }

    private fun curve(vararg minutesAgo: Int) = minutesAgo.map { SensorLanes(now - it * MINUTE, 110f, 115f) }
    private val flat = curve(15, 10, 5, 0)
    private fun stable(samples: List<SensorLanes>, raw: Boolean, mmol: Boolean) =
        CalibrationReminderPolicy.stable(samples.dropLast(1), samples.last(), raw, mmol)

    @Test fun roomCopyOfLiveSampleCannotHideALastMinuteJump() {
        val live = SensorLanes(now + 321, 113f, 115f)
        val history = curve(15, 10, 5, 1) + live.copy(timestamp = now)
        assertFalse(CalibrationReminderPolicy.stable(history, live, false, false))
        assertFalse(CalibrationReminderPolicy.stable(flat, flat.last().copy(timestamp = now - 1), false, false))
        assertFalse(stable(flat.map { it.copy(rawValue = 11557f) }, false, false))
    }

    @Test fun completeWindowWithJitterButNoGapsOrMissingLanes() {
        assertTrue(stable(flat, false, false))
        assertTrue(stable(curve(16, 11, 6, 0), true, false))
        assertFalse(stable(curve(14, 10, 5, 0), false, false))
        assertFalse(stable(curve(15, 8, 5, 0), false, false))
        // A stored copy of the incoming reading is normal. Earlier duplicate
        // timestamps must not count as separate evidence of stability.
        assertTrue(stable(curve(15, 10, 5, 0, 0), false, false))
        assertFalse(stable(curve(15, 10, 5, 5, 0), false, false))
        assertFalse(stable(flat.mapIndexed { i, p -> if (i == 1) p.copy(rawValue = Float.NaN) else p }, false, false))
        val autoOnly = flat.map { it.copy(rawValue = Float.NaN) }
        assertTrue(stable(autoOnly, false, false))
        assertFalse(stable(autoOnly, true, false))
    }

    @Test fun bothLanesMustStayFlatInEitherUnitIncludingTheLastMinute() {
        for (mmol in listOf(false, true)) {
            fun List<SensorLanes>.converted() = if (!mmol) this else map {
                it.copy(autoValue = GlucoseFormatter.mgToMmol(it.autoValue), rawValue = GlucoseFormatter.mgToMmol(it.rawValue))
            }
            assertTrue(stable(flat.converted(), false, mmol))
            for (sign in listOf(-1, 1)) {
                val lastJump = curve(15, 10, 5, 1) + flat.last().copy(autoValue = 110f + sign * 2)
                assertFalse(stable(lastJump.converted(), true, mmol))
                val excursion = flat.mapIndexed { i, p -> if (i == 1) p.copy(rawValue = 115f + sign * 13) else p }
                assertFalse(stable(excursion.converted(), false, mmol))
            }
        }
    }
}
