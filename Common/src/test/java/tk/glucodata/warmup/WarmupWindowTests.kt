package tk.glucodata.warmup

import org.junit.Assert.*
import org.junit.Test
import tk.glucodata.Notify

class WarmupWindowTests {
    private val start = 1_800_000_000_000L
    private val session = WarmupSession("A", start, 120 * MINUTE_MS)
    private val settings = WarmupSettings(true, WarmupMode.BALANCED)
    private val active = WarmupWindow.begin(session, settings)

    @Test fun skipAndTimeoutReleaseOnlyTheNewestFreshReadingAtNativePrecision() {
        val sample = start + 13 * MINUTE_MS + 847
        for (now in listOf(sample + 1, active.until)) {
            val closed = active.copy(last = sample).finish(now)
            for (output in listOf(false, true)) {
                assertFalse(closed.hides(start - 1, output))
                assertTrue(closed.hides(start, output))
                assertTrue(closed.hides(sample - MINUTE_MS, output))
                assertFalse(closed.hides(sample / 1000 * 1000, output))
                assertFalse(closed.hides(sample, output))
                assertFalse(closed.hides(now + 1, output))
            }
            assertEquals(closed, closed.change(settings.copy(enabled = false), now + 5))
            assertEquals(closed, closed.change(settings.copy(mode = WarmupMode.VENDOR), now + 10))
        }
    }

    @Test fun staleOrAbsentValuesNeverBecomeTheReleaseReading() {
        for (time in listOf(0L, active.until - Notify.glucosetimeout - 1)) {
            val closed = active.copy(last = time).finish(active.until)
            assertTrue(closed.hides(active.until - 1))
            assertFalse(closed.hides(active.until))
            assertTrue(closed.hides(start, exchange = true))
        }
    }

    @Test fun immediateOutputDoesNotEnableLocalDisplayOrUnhidePreviouslyHeldReadings() {
        val time = start + 3 * MINUTE_MS
        val immediate = settings.copy(immediateOutputs = WarmupOutput.ALL)
        val changed = active.change(immediate, time)
        assertTrue(changed.hides(time - 1, exchange = true))
        assertTrue(changed.hides(time))
        assertFalse(changed.hides(time, exchange = true))
        val alwaysSend = WarmupWindow.begin(session, immediate)
        assertFalse(alwaysSend.hides(start, exchange = true))
        assertTrue(alwaysSend.hides(start))
    }

    @Test fun exchangeOnlyNeverHidesLocalReadingsOrReplaysTheHeldBatch() {
        val config = settings.copy(immediateOutputs = WarmupOutput.LOCAL or WarmupOutput.XDRIP.bit)
        val sample = start + 3 * MINUTE_MS
        val window = WarmupWindow.begin(session, config).copy(last = sample)
        assertFalse(window.hides(sample))
        assertTrue(window.delaying(WarmupOutput.NIGHTSCOUT))
        assertFalse(window.delaying(WarmupOutput.XDRIP))
        val closed = window.finish(sample + 1000)
        assertFalse(closed.hides(start))
        assertTrue(WarmupOutput.NIGHTSCOUT.inMask(closed.delayedMask(start)))
        assertEquals(0, closed.delayedMask(sample))
    }

    @Test fun skipReleasesOnlyOutputsThatWereDelayedForThatSample() {
        val sample = start + MINUTE_MS
        val immediate = settings.copy(immediateOutputs = WarmupOutput.XDRIP.bit)
        val changed = WarmupWindow.begin(session, immediate).copy(last = sample).change(settings, sample + 1)
        assertTrue(WarmupOutput.NIGHTSCOUT.inMask(changed.delayedMask(sample)))
        assertFalse(WarmupOutput.XDRIP.inMask(changed.delayedMask(sample)))
        assertTrue(changed.delaying(WarmupOutput.XDRIP))
        val closed = changed.finish(sample + 2000)
        assertEquals(0, closed.delayedMask(sample))
        assertTrue(WarmupOutput.NIGHTSCOUT.inMask(closed.delayedMask(sample - 1000)))
        assertFalse(WarmupOutput.XDRIP.inMask(closed.delayedMask(sample - 1000)))
    }

    @Test fun multipleSharingChangesPreserveAllEarlierExclusions() {
        val immediate = settings.copy(immediateOutputs = WarmupOutput.ALL)
        val closed = active.change(immediate, start + MINUTE_MS)
            .change(settings, start + 2 * MINUTE_MS)
            .change(immediate, start + 3 * MINUTE_MS)
            .finish(start + 4 * MINUTE_MS)
        for (minute in 0..3) {
            val time = start + minute * MINUTE_MS
            assertEquals(minute % 2 == 0, closed.hides(time, exchange = true))
            assertTrue(closed.hides(time))
        }
    }

    @Test fun disablingOrShorteningClosesWithoutRestartingOrExposingAnOldBatch() {
        val sample = start + 11 * MINUTE_MS
        for (config in listOf(settings.copy(enabled = false), settings.copy(mode = WarmupMode.LIGHT))) {
            val closed = active.copy(last = sample).change(config, sample + 1)
            assertTrue(closed.finished)
            assertTrue(closed.hides(sample - MINUTE_MS))
            assertFalse(closed.hides(sample))
            assertEquals(closed, closed.change(settings, sample + 2))
        }
    }
}
