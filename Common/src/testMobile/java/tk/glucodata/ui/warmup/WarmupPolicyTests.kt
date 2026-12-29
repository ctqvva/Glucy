package tk.glucodata.ui.warmup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.SensorVendor
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.ManagedSensorUiSnapshot
import tk.glucodata.ui.GlucosePoint

class WarmupPolicyTests {
    private val session = WarmupSession("S-1", 1_800_000_000_000L, 120 * MINUTE_MS)
    private fun at(minute: Int) = session.startMs + minute * MINUTE_MS
    private fun point(minute: Int, mgdl: Int = 100) =
        GlucosePoint(mgdl.toFloat(), "", at(minute), sensorSerial = session.serial)

    @Test fun durationBoundariesAndMissingClock() {
        for ((mode, limit) in WarmupMode.entries.zip(listOf(10, 15, 60, 120))) {
            assertFalse(session.activeAt(mode, at(0) - 1))
            assertTrue(session.activeAt(mode, at(0)))
            assertTrue(session.activeAt(mode, at(limit) - 1))
            assertFalse(session.activeAt(mode, at(limit)))
            assertFalse(session.copy(startMs = 0).activeAt(mode, 1))
        }
    }

    @Test fun measuredZeroNoiseCanFinishEachAdaptiveModeOnlyAtItsFloor() {
        val records = (1..18).map { point(it) }
        for ((mode, floor) in WarmupMode.entries.zip(listOf(5, 7, 15))) {
            assertFalse(session.settled(mode, records, at(floor) - 1))
            assertTrue(session.settled(mode, records, at(floor)))
        }
        assertFalse(session.settled(WarmupMode.VENDOR, records, at(18)))
    }

    @Test fun aSmoothInsertionFallIsNotQuietAndLaterNoiseDoesNotRestartTheNotice() {
        val fall = (1..7).map { point(it, 220 - 18 * it) }
        val steady = (8..12).map { point(it, 89) }
        val records = fall + steady + point(13, 180)
        assertFalse(session.settled(WarmupMode.LIGHT, records, at(5)))
        assertFalse(session.settled(WarmupMode.BALANCED, records, at(7)))
        assertTrue(session.settled(WarmupMode.BALANCED, records, at(12)))
        assertTrue(session.settled(WarmupMode.BALANCED, records.reversed(), at(13)))
    }

    @Test fun missingInvalidForeignImportedAndDuplicatePointsCannotSupplyEvidence() {
        val insufficient = listOf(point(3), point(4), point(5), point(6))
        val extras = listOf(point(7, 0), point(7, 700), point(7).copy(sensorSerial = "S-2"),
            point(7).copy(source = GlucoseReadingSource.IMPORT), point(6), point(-1), point(8))
        for (extra in extras) {
            assertFalse(extra.toString(), session.settled(WarmupMode.BALANCED, insufficient + extra, at(7)))
        }
    }

    @Test fun sparseAndNoisySeriesStayFlaggedButFiveMinuteSensorsCanSettle() {
        val noisy = (1..30).map { point(it, if (it % 2 == 0) 92 else 108) }
        assertFalse(session.settled(WarmupMode.BALANCED, noisy, at(12)))
        assertFalse(session.settled(WarmupMode.FULL, noisy, at(30)))
        val sparse = listOf(1, 2, 3, 4, 17).map { point(it) }
        assertFalse(session.settled(WarmupMode.FULL, sparse, at(17)))
        assertTrue(session.settled(WarmupMode.FULL, (1..5).map { point(5 * it) }, at(25)))
    }

    @Test fun vendorModePreservesDeviceSpecificTimingAndExcludesFollowers() {
        for ((vendor, minutes) in listOf(SensorVendor.DEXCOM to 62, SensorVendor.YUWELL to 40,
            SensorVendor.SINOCARE to 120, SensorVendor.ISENS to 30, SensorVendor.OTTAI to 30)) {
            assertEquals(minutes * MINUTE_MS, vendorWarmupDuration(vendor, minutes * MINUTE_MS))
        }
        assertEquals(60 * MINUTE_MS, vendorWarmupDuration(SensorVendor.SIBIONICS, 0))
        assertEquals(60 * MINUTE_MS, vendorWarmupDuration(SensorVendor.MICROTECH, 0))
        val follower = ManagedSensorUiSnapshot("S-1", "", "", uiFamily = ManagedSensorUiFamily.MQ,
            startTimeMs = at(0), readsOverBluetooth = false)
        assertEquals(null, warmupSession("S-1", follower, nowMs = at(1)))
        assertEquals(null, warmupSession("S-1", follower.copy(uiFamily = ManagedSensorUiFamily.NIGHTSCOUT,
            readsOverBluetooth = true), nowMs = at(1)))
    }
}
