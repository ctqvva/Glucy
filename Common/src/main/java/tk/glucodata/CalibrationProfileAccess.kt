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

    /** Same exact-profile bounds and root checks on both Wear Data Layer and
     * the authenticated read-only Clone path. */
    internal fun validateWearProfileRoot(json: String, expected: String, allowNativeAlias: Boolean = false): org.json.JSONObject? {
        if (json.toByteArray(Charsets.UTF_8).size !in 1..WearCalibrationPayload.MAX_MIRROR_PROFILE_BYTES) return null
        val root = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return null
        val source = root.optString("sensorId")
        if (root.optInt("version") != 2 || root.optString("units") !in setOf("mg/dL", "mmol/L") ||
            root.optLong("revision", -1L) < 0L || root.optLong("createdAt", -1L) != root.optLong("revision") ||
            root.optJSONArray("calibrations") == null || !SensorIdentity.isUsableSensorId(source) ||
            (!SensorIdentity.sharesCalibrations(expected, source) && (!allowNativeAlias ||
                SensorIdentity.resolveNativeHistorySensorNames(source).none { it.equals(expected, ignoreCase = true) }))) return null
        return root
    }

    /** Called only by native's authenticated read-only source path. Ordinary
     * Clone revision and manual calibration arbitration stay exactly as before. */
    @JvmStatic
    fun applyWearCloneSourceProfile(profileJson: String?, nativeId: String?, authenticatedConnectionIdentity: String?): Boolean {
        if (Applic.isWearable || profileJson.isNullOrBlank() || nativeId.isNullOrBlank() ||
            authenticatedConnectionIdentity.isNullOrBlank()) return false
        return runCatching {
            val root = org.json.JSONObject(profileJson)
            val mask = if (root.has("sourceIntegratedLanes")) root.optInt("sourceIntegratedLanes", -1) else 0
            if (mask !in 0..3 || mask != 0 && root.optBoolean("overwriteSensorValues")) return false
            val hadMarker = root.has("sourceIntegratedLanes")
            root.remove("sourceIntegratedLanes")
            val plain = if (hadMarker) root.toString() else profileJson
            val validated = validateWearProfileRoot(plain, nativeId, allowNativeAlias = true) ?: return false
            // Do not feed malformed child rows to the ordinary destructive
            // importer (which deliberately tolerates partial user files).
            val rows = validated.getJSONArray("calibrations")
            for (i in 0 until rows.length()) {
                val row = rows.optJSONObject(i) ?: return false
                if (row.optLong("timestamp", 0) <= 0 ||
                    !SensorIdentity.sharesCalibrations(row.optString("sensorId"), validated.getString("sensorId")) ||
                    row.opt("isEnabled") !is Boolean || row.opt("isRawMode") !is Boolean ||
                    listOf("sensorValue", "sensorValueRaw", "sensorValueStock", "userValue").any { field ->
                        val n = row.opt(field) as? Number
                        n == null || !n.toFloat().isFinite() || n.toFloat() < 0f
                    } || row.optDouble("userValue") <= 0.0) return false
            }
            CloneSensorRegistry.acceptWearCloneRole(nativeId, authenticatedConnectionIdentity, mask) {
                importMirrorProfileFromJson(plain, nativeId)
            }
        }.getOrDefault(false)
    }

}
