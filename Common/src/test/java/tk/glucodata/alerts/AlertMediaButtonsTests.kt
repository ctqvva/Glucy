package tk.glucodata.alerts

import android.content.Intent
import android.view.KeyEvent
import android.os.Looper
import android.os.SystemClock
import android.media.MediaPlayer
import android.media.Ringtone
import org.robolectric.Shadows.shadowOf
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource
import tk.glucodata.Applic
import tk.glucodata.RestrictedMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = AlertVolumeTestApplication::class)
class AlertMediaButtonsTests {
    @Before fun prepare() {
        Applic.app = RuntimeEnvironment.getApplication() as AlertVolumeTestApplication
        clearRestrictions()
    }

    @After fun clearRestrictions() {
        RestrictedMode.update(Applic.app) { it.copy(enabled = false, allowAlarmStop = false) }
    }

    private fun press(
        code: Int, action: Int = KeyEvent.ACTION_DOWN, repeats: Int = 0,
        downTime: Long = SystemClock.uptimeMillis(), eventTime: Long = SystemClock.uptimeMillis()
    ) = Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(
        Intent.EXTRA_KEY_EVENT, KeyEvent(downTime, eventTime, action, code, repeats)
    )

    @Test fun sessionIsInherentButRespectsRestrictionsAtCreationAndDispatch() {
        var calls = 0
        val buttons = checkNotNull(AlertMediaButtons.start { calls++ })
        try {
            assertTrue(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
            RestrictedMode.update(Applic.app) { it.copy(enabled = true, allowAlarmStop = false) }
            RestrictedMode.lock()
            assertNull(AlertMediaButtons.start { fail() })
            assertFalse(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PLAY)))
            assertEquals(1, calls)
            RestrictedMode.update(Applic.app) { it.copy(allowAlarmStop = true) }
            val permitted = checkNotNull(AlertMediaButtons.start { calls++ })
            try {
                assertTrue(permitted.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PAUSE)))
                assertEquals(2, calls)
            } finally {
                permitted.close()
            }
        } finally {
            buttons.close()
        }
    }

    @Test fun onlyFirstPlayPauseOrHeadsetDownIsEligible() {
        var calls = 0
        val buttons = AlertMediaButtons(allowed = { true }) { calls++ }
        for (code in listOf(KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK)) {
            assertTrue(buttons.onMediaButtonEvent(press(code)))
            assertFalse(buttons.onMediaButtonEvent(press(code, KeyEvent.ACTION_UP)))
            assertFalse(buttons.onMediaButtonEvent(press(code, repeats = 1)))
        }
        assertFalse(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_NEXT)))
        assertFalse(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_VOLUME_DOWN)))
        assertFalse(buttons.onMediaButtonEvent(Intent(Intent.ACTION_MEDIA_BUTTON)))
        buttons.onPause()
        assertEquals(4, calls)
    }

    @Test fun priorPressCannotSilenceCurrentSession() {
        val oldTime = SystemClock.uptimeMillis()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        var calls = 0
        val buttons = checkNotNull(AlertMediaButtons.start { calls++ })
        try {
            val play = KeyEvent.KEYCODE_MEDIA_PLAY
            assertFalse(buttons.onMediaButtonEvent(press(play, downTime = oldTime, eventTime = oldTime)))
            assertFalse(buttons.onMediaButtonEvent(press(play, downTime = oldTime)))
            assertFalse(buttons.onMediaButtonEvent(press(play, eventTime = oldTime)))
            assertEquals(0, calls)
            assertTrue(buttons.onMediaButtonEvent(press(play)))
            assertEquals(1, calls)
        } finally {
            buttons.close()
        }
    }

    @Test fun delayedPressDoesNotInterruptNextPlayingTone() {
        // Exercise the real alert playback handle; its start/stop methods aren't public APIs.
        val handleType = Class.forName("tk.glucodata.Notify\$AlertSoundHandle")
        val constructor = handleType.getDeclaredConstructor(Ringtone::class.java, MediaPlayer::class.java, String::class.java)
            .apply { isAccessible = true }
        val play = handleType.getDeclaredMethod("play").apply { isAccessible = true }
        val stop = handleType.getDeclaredMethod("stop").apply { isAccessible = true }
        val controls = handleType.getDeclaredField("mediaButtons").apply { isAccessible = true }
        ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource("file:///alert.ogg"), ShadowMediaPlayer.MediaInfo(60_000, 0))

        val oldTime = SystemClock.uptimeMillis()
        shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        var oldPress = press(KeyEvent.KEYCODE_MEDIA_PLAY, downTime = oldTime, eventTime = oldTime)
        repeat(2) {
            val player = MediaPlayer().apply {
                setDataSource("file:///alert.ogg")
                prepare()
                isLooping = true
            }
            val tone = constructor.newInstance(null, player, "Test alert")
            try {
                play.invoke(tone)
                assertTrue(player.isPlaying)
                val buttons = controls.get(tone) as AlertMediaButtons?
                if (Applic.isWearable) {
                    assertNull(buttons) // Phone-only controls must not affect Wear playback.
                } else {
                    checkNotNull(buttons)
                    buttons.onPause()
                    assertFalse(buttons.onMediaButtonEvent(oldPress))
                    assertTrue(player.isPlaying)
                    val freshPress = press(KeyEvent.KEYCODE_MEDIA_PAUSE)
                    assertTrue(buttons.onMediaButtonEvent(freshPress))
                    assertEquals(ShadowMediaPlayer.State.END, shadowOf(player).state)
                    oldPress = freshPress // A queued copy must not affect the next tone.
                }
            } finally {
                stop.invoke(tone)
            }
            shadowOf(Looper.getMainLooper()).idleFor(100, TimeUnit.MILLISECONDS)
        }
    }

    @Test fun finishedRingtoneReleasesControlsWithoutStoppingAlert() {
        var playing = true
        val buttons = checkNotNull(AlertMediaButtons.start({ playing }) { fail() })
        playing = false
        shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        // No callback should revive the released session even if the ringtone is reused.
        playing = true
        assertFalse(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PLAY)))
        buttons.close()
    }

    @Test fun finishedRingtoneDoesNotConsumePressBeforeNextPoll() {
        val buttons = AlertMediaButtons({ false }, { true }) { fail() }
        assertFalse(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PAUSE)))
    }

    @Test fun restrictionOrLateCallbackCannotSilenceAnotherTone() {
        var allowed = true
        val old = AlertMediaButtons(allowed = { allowed }) { fail() }
        allowed = false
        assertFalse(old.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PAUSE)))
        old.close()
        allowed = true
        assertFalse(old.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PAUSE)))
    }

    @Test fun onlyAcceptedPressRecordsToneSilencing() {
        fun silences() = tk.glucodata.SensorTraceRing.snapshot().count { "Tone silenced by media key" in it }
        val before = silences()
        val buttons = AlertMediaButtons(allowed = { true }) {}
        buttons.onPause()
        assertFalse(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.ACTION_UP)))
        assertEquals(before, silences())
        assertTrue(buttons.onMediaButtonEvent(press(KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertEquals(before + 1, silences())
    }
}
