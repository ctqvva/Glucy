package tk.glucodata.ui.warmup

import android.content.Context
import android.content.SharedPreferences
import tk.glucodata.settings.SettingsRegistry

internal data class WarmupSettings(
    val enabled: Boolean,
    val mode: WarmupMode,
    private val skipped: Set<String> = emptySet(),
) {
    fun skipped(session: WarmupSession) = session.key in skipped
}

private const val SKIPPED = "sensor_warmup_skipped"
private val WarmupSession.key get() = "$startMs/$serial"

internal class WarmupPreferences(context: Context) {
    val prefs = context.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE)

    fun read(): WarmupSettings {
        val stored = SettingsRegistry.WARMUP_MODE.readString(prefs)
        return WarmupSettings(
            SettingsRegistry.WARMUP_ENABLED.readBool(prefs),
            WarmupMode.entries.firstOrNull { it.name == stored } ?: WarmupMode.BALANCED,
            prefs.getStringSet(SKIPPED, null).orEmpty(),
        )
    }

    fun enable(enabled: Boolean) = prefs.edit().putBoolean(SettingsRegistry.WARMUP_ENABLED.key, enabled).apply()
    fun select(mode: WarmupMode) = prefs.edit().putString(SettingsRegistry.WARMUP_MODE.key, mode.name).apply()

    /** Called on the UI thread. Keep skips across restart, never across sensor activations. */
    fun skip(session: WarmupSession, nowMs: Long) {
        val recent = prefs.getStringSet(SKIPPED, null).orEmpty().filterTo(mutableSetOf()) {
            val start = it.substringBefore('/').toLongOrNull() ?: return@filterTo false
            nowMs - start in 0 until 255 * MINUTE_MS
        }
        prefs.edit().putStringSet(SKIPPED, recent + session.key).apply()
    }

    fun observeChanges(refresh: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == SKIPPED || key == SettingsRegistry.WARMUP_ENABLED.key ||
                key == SettingsRegistry.WARMUP_MODE.key
            ) refresh()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
