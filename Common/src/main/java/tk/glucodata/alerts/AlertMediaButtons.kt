package tk.glucodata.alerts

import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import tk.glucodata.Applic
import tk.glucodata.Log
import tk.glucodata.RestrictedMode

/** One session per playing tone. Never route a late button to a global "current" alarm. */
class AlertMediaButtons internal constructor(
    private val allowed: () -> Boolean,
    private val silence: Runnable
) : MediaSession.Callback(), AutoCloseable {
    private var session: MediaSession? = null
    @Volatile private var closed = false

    companion object {
        @JvmStatic
        fun start(silence: Runnable): AlertMediaButtons? {
            val buttons = AlertMediaButtons({
                AlertRepository.mediaButtonSilence && RestrictedMode.allowsAlarmStop()
            }, silence)
            try {
                if (!buttons.allowed()) return null
                val session = MediaSession(Applic.app, "AlertTone")
                buttons.session = session
                session.setCallback(buttons, Handler(Looper.getMainLooper()))
                session.setPlaybackState(PlaybackState.Builder()
                    .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE)
                    .setState(PlaybackState.STATE_PLAYING, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                    .build())
                session.isActive = true
                return buttons
            } catch (e: RuntimeException) {
                buttons.close()
                Log.stack("AlertMediaButtons", "start", e)
                return null
            }
        }
    }

    // Only explicit key presses. A transport pause from another app isn't an acknowledgement.
    @Suppress("DEPRECATION")
    override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
        if (closed || mediaButtonIntent.action != Intent.ACTION_MEDIA_BUTTON) return false
        val event = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT) ?: return false
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0 || event.isCanceled) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK -> Unit
            else -> return false
        }
        if (!allowed()) return false
        silence.run()
        return true
    }

    override fun close() {
        closed = true
        try {
            session?.release()
        } catch (e: RuntimeException) {
            Log.stack("AlertMediaButtons", "release", e)
        }
        session = null
    }
}
