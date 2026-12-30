package tk.glucodata

import androidx.annotation.Keep

/**
 * Bridge between native Clone calibration-profile transfer and the flavor-owned
 * profile provider.
 *
 * This object's own static methods are a **JNI contract**: `curve/javacurve.cpp`
 * does `FindClass("tk/glucodata/CalibrationProfileAccess")` and
 * `GetStaticMethodID` for both methods, so they keep their names (`@Keep` + the
 * keep rule). Inside, it no longer resolves CalibrationManager by name: the phone
 * registers its [CalibrationProfileBridge] from [Specific.registerBridges] and the
 * methods delegate (plan P1/Q1).
 *
 * Every method keeps the old reflective failure contract: a failure degrades to
 * null/false instead of reaching the caller.
 */
@Keep
object CalibrationProfileAccess {
    private const val TAG = "CalibrationProfileAccess"

    @Volatile
    private var bridge: CalibrationProfileBridge? = null

    /** Registration-completeness check (plan §6 Q1). */
    @JvmStatic
    fun isRegistered(): Boolean = bridge != null

    @JvmStatic
    fun register(bridge: CalibrationProfileBridge) {
        this.bridge = bridge
    }

    @JvmStatic
    fun onDisplayUnitChanged() {
        runCatching { bridge?.onDisplayUnitChanged() }
            .onFailure { Log.stack(TAG, "onDisplayUnitChanged failed", it) }
    }

    @JvmStatic
    fun mirrorProfileSensorIds(): Array<String> =
        runCatching { bridge?.mirrorProfileSensorIds() ?: emptyArray() }
            .onFailure { Log.stack(TAG, "mirrorProfileSensorIds failed", it) }
            .getOrDefault(emptyArray())

    @JvmStatic
    fun exportProfileForSensorAsJson(sensorId: String?): String? {
        if (sensorId.isNullOrBlank()) return null
        return runCatching { bridge?.exportProfileForSensorAsJson(sensorId) }
            .onFailure { Log.stack(TAG, "exportProfileForSensorAsJson failed for sensor=$sensorId", it) }
            .getOrNull()
    }

    /** Phone → paired watch only. Ordinary Clone profile import/export stays unchanged. */
    internal fun exportWearCloneProfileForSensorAsJson(sensorId: String): String? =
        runCatching { bridge?.exportWearCloneProfileForSensorAsJson(sensorId) }
            .onFailure { Log.stack(TAG, "exportWearCloneProfileForSensorAsJson failed", it) }
            .getOrNull()

    @JvmStatic
    fun importMirrorProfileFromJson(json: String?, overrideSensorId: String? = null): Boolean {
        if (json.isNullOrBlank()) return false
        return runCatching { bridge?.importMirrorProfileFromJson(json, overrideSensorId) }
            .onFailure { Log.stack(TAG, "importMirrorProfileFromJson failed for sensor=$overrideSensorId", it) }
            .getOrNull() ?: false
    }

    /** Called only by native's authenticated read-only source path. Ordinary
     * Clone revision and manual calibration arbitration stay exactly as before. */
    @JvmStatic
    fun applyWearCloneSourceProfile(profileJson: String?, nativeId: String?, authenticatedConnectionIdentity: String?): Boolean {
        if (Applic.isWearable || profileJson.isNullOrBlank() || nativeId.isNullOrBlank() ||
            authenticatedConnectionIdentity.isNullOrBlank()) return false
        return runCatching {
            val root = org.json.JSONObject(profileJson)
            val source = root.optString("sensorId")
            if (!SensorIdentity.isUsableSensorId(source) ||
                (!SensorIdentity.sharesCalibrations(source, nativeId) &&
                    SensorIdentity.resolveNativeHistorySensorNames(source).none { it.equals(nativeId, ignoreCase = true) }) ||
                root.optInt("version") != 2 || root.optJSONArray("calibrations") == null) return false
            val mask = if (root.has("sourceIntegratedLanes")) root.optInt("sourceIntegratedLanes", -1) else 0
            if (mask !in 0..3 || mask != 0 && root.optBoolean("overwriteSensorValues")) return false
            if (!CloneSensorRegistry.acceptWearCloneRole(nativeId, authenticatedConnectionIdentity, mask)) return false
            val hadMarker = root.has("sourceIntegratedLanes")
            root.remove("sourceIntegratedLanes")
            importMirrorProfileFromJson(if (hadMarker) root.toString() else profileJson, nativeId)
        }.getOrDefault(false)
    }

}
