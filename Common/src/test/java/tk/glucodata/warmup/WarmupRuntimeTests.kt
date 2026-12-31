package tk.glucodata.warmup

import android.app.Application
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.Applic
import tk.glucodata.LiveReadingLanes
import tk.glucodata.SensorWarmup
import tk.glucodata.WearSync2
import java.nio.ByteBuffer

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF)
class WarmupRuntimeTests {
    private val context get() = RuntimeEnvironment.getApplication()
    private val now = System.currentTimeMillis() / 1000 * 1000
    private val session = WarmupSession("TESTA", now - 7 * MINUTE_MS, 60 * MINUTE_MS, setOf("TESTA", "ALIAS"))

    @Test fun liveDecisionSurvivesRestartAndKeepsOtherSensorsIndependent() {
        SensorWarmup.initialize(context)
        SensorWarmup.register(session)
        val other = session.copy(serial = "TESTB", aliases = setOf("TESTB"))
        SensorWarmup.register(other)
        val unit = Applic.unit
        try {
            for (minute in 3..7) {
                val time = session.startMs + minute * MINUTE_MS
                Applic.unit = minute % 2
                val lanes = LiveReadingLanes.stock(if (Applic.unit == 1) 5f else 90f, Float.NaN)
                SensorWarmup.onReading("TESTA", session.startMs, time, lanes, 0f, 0)
                SensorWarmup.onReading("TESTA", session.startMs, time, lanes, 0f, 0)
                assertEquals(minute < 7, SensorWarmup.hidden("alias", time))
            }
        } finally {
            Applic.unit = unit
        }
        SensorWarmup.initialize(context)
        assertTrue(SensorWarmup.hidden("ALIAS", now - MINUTE_MS, true))
        assertFalse(SensorWarmup.hidden("TESTA", now))
        assertTrue(SensorWarmup.hidden("TESTB", now))
        assertNull(SensorWarmup.exchangeWindows("TESTB", other.startMs))
        assertArrayEquals(longArrayOf(session.startMs / 1000, now / 1000),
            SensorWarmup.exchangeWindows("TESTA", session.startMs))
        val replacement = session.copy(startMs = now)
        assertFalse(SensorWarmup.register(replacement)!!.finished)
    }

    @Test fun storesThatRunBeforeLiveDispatchSendOnlyTheReadingThatEndsWarmup() {
        SensorWarmup.initialize(context)
        SensorWarmup.register(session)
        val sent = java.util.concurrent.LinkedBlockingQueue<Long>()
        for (minute in 3..7) {
            val time = session.startMs + minute * MINUTE_MS
            SensorWarmup.whenShareable("ALIAS", time, WarmupOutput.SYAI) { sent.add(time) }
            SensorWarmup.onReading("TESTA", session.startMs, time, LiveReadingLanes.stock(90f, Float.NaN), 0f, 0)
        }
        assertEquals(now, sent.poll(3, java.util.concurrent.TimeUnit.SECONDS))
        SensorWarmup.whenShareable("TESTA", now - MINUTE_MS, WarmupOutput.SYAI) { fail("held row replayed") }
        assertTrue(sent.isEmpty())
    }

    @Test fun outputChoicesSurviveRestartAndDoNotReviveHeldRows() {
        val preferences = WarmupPreferences(context)
        preferences.share(WarmupOutput.LIBREVIEW, true)
        SensorWarmup.initialize(context)
        val window = SensorWarmup.register(session)!!
        assertNull(SensorWarmup.exchangeWindows("TESTA", session.startMs, WarmupOutput.NIGHTSCOUT))
        assertArrayEquals(longArrayOf(), SensorWarmup.exchangeWindows("ALIAS", session.startMs, WarmupOutput.LIBREVIEW))
        val changed = window.change(preferences.read().copy(immediateOutputs = WarmupOutput.NIGHTSCOUT.bit), now - MINUTE_MS)
        val finished = changed.copy(last = now).finish(now)
        SensorWarmup.receiveWindow("TESTA", SensorWarmup.encode(finished).toByteArray(), localOwner = false)
        SensorWarmup.initialize(context)
        assertArrayEquals(longArrayOf(session.startMs / 1000, now / 1000 - 60),
            SensorWarmup.exchangeWindows("TESTA", session.startMs, WarmupOutput.NIGHTSCOUT))
        assertArrayEquals(longArrayOf(now / 1000 - 60, now / 1000),
            SensorWarmup.exchangeWindows("TESTA", session.startMs, WarmupOutput.LIBREVIEW))
        assertTrue(SensorWarmup.hidden("TESTA", now - 1))
        assertEquals(0, SensorWarmup.delayedMask("TESTA", now))
    }

    @Test fun mirrorWaitsForOwnerAcrossDeadlineAndRestart() {
        SensorWarmup.initialize(context)
        val old = session.copy(startMs = now - 16 * MINUTE_MS)
        val active = WarmupWindow.begin(old, WarmupSettings(true, WarmupMode.BALANCED))
            .copy(last = now - 3 * MINUTE_MS)
        fun receive(w: WarmupWindow) =
            SensorWarmup.receiveWindow("TESTA", SensorWarmup.encode(w).toByteArray(), localOwner = false)
        receive(active)
        SensorWarmup.initialize(context)
        assertTrue(SensorWarmup.hidden("TESTA", active.last))
        assertNull(SensorWarmup.exchangeWindows("TESTA", old.startMs))
        val ownerLast = now - 2 * MINUTE_MS
        receive(active.copy(last = ownerLast).finish(active.until))
        assertTrue(SensorWarmup.hidden("TESTA", active.last))
        assertFalse(SensorWarmup.hidden("TESTA", ownerLast))
        receive(active)
        assertTrue(SensorWarmup.window(old)!!.finished)
    }

    @Test fun mirrorSkipKeepsOlderSampleOutOfLocalAndDelayedOutputsUntilOwnerReplies() {
        SensorWarmup.initialize(context)
        val active = WarmupWindow.begin(session, WarmupSettings(true, WarmupMode.BALANCED))
            .copy(last = now - MINUTE_MS)
        fun receive(w: WarmupWindow) =
            SensorWarmup.receiveWindow("TESTA", SensorWarmup.encode(w).toByteArray(), localOwner = false)
        receive(active)
        SensorWarmup.skip(session)
        assertTrue(SensorWarmup.hidden("TESTA", active.last))
        assertNull(SensorWarmup.exchangeWindows("TESTA", session.startMs))

        SensorWarmup.initialize(context)
        receive(active)
        val request = SensorWarmup.decode(SensorWarmup.peerWindow("TESTA")!!.decodeToString())
        assertTrue(request.awaitingOwner && request.skipRequested)
        assertFalse(request.finished)
        assertNull(SensorWarmup.exchangeWindows("TESTA", session.startMs))

        receive(active.copy(last = now).finish(now))
        assertFalse(SensorWarmup.window(session)!!.skipRequested)
        assertTrue(SensorWarmup.hidden("TESTA", active.last))
        assertFalse(SensorWarmup.hidden("TESTA", now))
        assertArrayEquals(longArrayOf(session.startMs / 1000, now / 1000),
            SensorWarmup.exchangeWindows("TESTA", session.startMs))
    }

    @Test fun resolvedDisplayCannotSubstituteForStockWarmupEvidence() {
        WarmupPreferences(context).select(WarmupMode.FULL)
        SensorWarmup.initialize(context)
        val full = session.copy(startMs = now - 15 * MINUTE_MS)
        SensorWarmup.register(full)
        for (i in 8 downTo 0) {
            val resolved = LiveReadingLanes.resolved(if (i % 2 == 0) 250f else 75f)
            val lanes = if (i < 5) resolved.withStockEvidence(100f) else resolved
            SensorWarmup.onReading(full.serial, full.startMs, now - i * MINUTE_MS, lanes, 0f, 0)
            assertEquals(i == 0, SensorWarmup.window(full)!!.finished)
        }
    }

    @Test fun firstContactAfterBalancedDeadlineCannotReopenInLongerModes() {
        val prefs = WarmupPreferences(context)
        SensorWarmup.initialize(context)
        val late = session.copy(startMs = now - 20 * MINUTE_MS, vendorDurationMs = 120 * MINUTE_MS)
        assertTrue(SensorWarmup.register(late)!!.finished)
        for (mode in listOf(WarmupMode.FULL, WarmupMode.VENDOR)) {
            prefs.select(mode)
            SensorWarmup.initialize(context)
            assertTrue(SensorWarmup.register(late)!!.finished)
            assertFalse(SensorWarmup.hidden("TESTA", now))
            assertArrayEquals(longArrayOf(), SensorWarmup.exchangeWindows("TESTA", late.startMs))
        }
    }

    @Test fun disabledSessionCannotBeRetroactivelyHidden() {
        val prefs = WarmupPreferences(context)
        prefs.enable(false)
        SensorWarmup.initialize(context)
        SensorWarmup.register(session)
        prefs.enable(true)
        assertTrue(SensorWarmup.register(session)!!.finished)
        assertFalse(SensorWarmup.hidden("TESTA", now))
        assertFalse(SensorWarmup.hidden("TESTA", now, exchange = true))
    }

    @Test fun peerHistoryCarriesOnlyItsOwnExclusionsAndCannotReopenAClosedWindow() {
        SensorWarmup.initialize(context)
        val w = SensorWarmup.register(session)!!
        val data = WearSync2.encodeChunk("TESTA", longArrayOf(now / 1000, 900, 0), 0, 1, true,
            0L, false, false, null, null)
        val trailer = WearSync2.decodeTrailers(ByteBuffer.wrap(data), 5 + "TESTA".length + 16, 1)
        val wire = SensorWarmup.decode(trailer.warmup!!.decodeToString())
        assertEquals(setOf("TESTA"), wire.session.aliases)
        assertEquals(w.until, wire.until)
        val closed = SensorWarmup.encode(w.copy(last = now).finish(now)).toByteArray()
        SensorWarmup.receiveWindow("TESTA", closed, false)
        SensorWarmup.receiveWindow("TESTA", trailer.warmup, false)
        assertTrue(SensorWarmup.window(session)!!.finished)
        assertFalse(SensorWarmup.hidden("ALIAS", now))
        assertTrue(SensorWarmup.hidden("ALIAS", now - MINUTE_MS))
    }
}
