package tk.glucodata.warmup

import android.content.Context
import android.content.SharedPreferences
import tk.glucodata.SensorWarmup
import tk.glucodata.Applic
import tk.glucodata.WearPrefsSync
import tk.glucodata.settings.SettingsRegistry

internal data class WarmupSettings(val enabled: Boolean, val mode: WarmupMode, val immediateOutputs: Int = 0) {
    val delayLocal get() = immediateOutputs and WarmupOutput.LOCAL == 0
    val delayedMask get() = (WarmupOutput.ALL or WarmupOutput.LOCAL) and immediateOutputs.inv()
    fun shares(output: WarmupOutput) = output.inMask(immediateOutputs)
}

internal class WarmupPreferences(context: Context) {
    private val prefs = context.getSharedPreferences(SettingsRegistry.FILE, Context.MODE_PRIVATE)

    fun read(): WarmupSettings {
        val stored = SettingsRegistry.WARMUP_MODE.readString(prefs)
        return WarmupSettings(
            SettingsRegistry.WARMUP_ENABLED.readBool(prefs),
            WarmupMode.entries.firstOrNull { it.name == stored } ?: WarmupMode.BALANCED,
            SettingsRegistry.WARMUP_IMMEDIATE_OUTPUTS.readInt(prefs),
        )
    }

    private fun update(edit: SharedPreferences.Editor) {
        edit.apply()
        if (Applic.app != null) {
            SensorWarmup.settingsChanged(read())
            WearPrefsSync.push()
        }
    }

    fun enable(enabled: Boolean) = update(prefs.edit().putBoolean(SettingsRegistry.WARMUP_ENABLED.key, enabled))
    fun select(mode: WarmupMode) = update(prefs.edit().putString(SettingsRegistry.WARMUP_MODE.key, mode.name))

    fun delayLocal(enabled: Boolean) = setImmediate(WarmupOutput.LOCAL, !enabled)
    fun delayAllOutputs(enabled: Boolean) = setImmediate(WarmupOutput.ALL, !enabled)
    fun share(output: WarmupOutput, enabled: Boolean) = setImmediate(output.bit, enabled)

    private fun setImmediate(bits: Int, enabled: Boolean) {
        val mask = read().immediateOutputs
        val updated = if (enabled) mask or bits else mask and bits.inv()
        update(prefs.edit().putInt(SettingsRegistry.WARMUP_IMMEDIATE_OUTPUTS.key, updated))
    }

    fun observeChanges(refresh: () -> Unit): () -> Unit {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == SettingsRegistry.WARMUP_IMMEDIATE_OUTPUTS.key ||
                key == SettingsRegistry.WARMUP_ENABLED.key || key == SettingsRegistry.WARMUP_MODE.key
            ) refresh()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
}
