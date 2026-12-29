package tk.glucodata

object SyncedWearCalibrationProvider : CalibrationProvider {
    private const val MGDL_PER_MMOL = 18.0182f
    private const val PREFS = "tk.glucodata_preferences"
    private const val KEY = "wear_synced_calibration_v1"
    // Keep the existing display cache readable by older Wear builds. The exact
    // profile is saved atomically with it and must describe that very payload.
    private const val PROFILE_KEY = "wear_synced_clone_profile_v1."

    // Keyed by canonical sensor id. A single slot meant a second sensor's serve
    // overwrote the first one's anchors, so whichever sensor reported last was
    // the only one that stayed calibrated.
    private val payloads = java.util.concurrent.ConcurrentHashMap<String, WearCalibrationPayload>()

    @Volatile
    private var restored = false

    /** The last accepted payload's: the highest one would hide a change made under an earlier phone clock. */
    @Volatile
    private var revision = 0L

    private fun keyOf(sensorId: String): String =
        (runCatching { SensorIdentity.canonicalSensorId(sensorId) }.getOrNull() ?: sensorId).lowercase()

    /**
     * The payload used to live only in memory, so every app restart left the
     * watch believing the sensor was uncalibrated until the next serve landed —
     * the displayed value flipped between the calibrated and uncalibrated lane
     * on each reopen. Persist it so the choice is stable across restarts.
     */
    @Synchronized
    private fun restoreLocked() {
        if (restored) return
        restored = true
        runCatching {
            val prefs = Applic.app?.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE) ?: return@runCatching
            stored(prefs, includeMirrorProfile = true).values.forEach { payloads[keyOf(it.sensorId)] = it }
            revision = payloads.values.maxOfOrNull { it.revision } ?: 0L
        }.onFailure { Log.stack("SyncedWearCalibration", "restore", it) }
    }

    private fun stored(prefs: android.content.SharedPreferences, includeMirrorProfile: Boolean = false): Map<String, WearCalibrationPayload> =
        prefs.all.keys
            .filter { it == KEY || it.startsWith("$KEY.") }
            .mapNotNull { prefKey ->
                runCatching {
                    val payload = decodeStored(prefs, prefKey) ?: return@runCatching null
                    if (!includeMirrorProfile) payload else {
                        val extended = decodeStored(prefs, PROFILE_KEY + prefKey)
                        // A downgraded build may have written a new base payload
                        // without touching the extra key. Never resurrect its old profile.
                        if (extended != null && extended.copy(mirrorProfileJson = null) == payload)
                            payload.copy(mirrorProfileJson = validatedProfile(extended)) else payload
                    }
                }.getOrNull()?.let { prefKey to it }
            }
            .toMap()

    private fun decodeStored(prefs: android.content.SharedPreferences, prefKey: String): WearCalibrationPayload? =
        runCatching {
            WearCalibrationPayload.decode(
                android.util.Base64.decode(prefs.getString(prefKey, null).orEmpty(), android.util.Base64.NO_WRAP),
            )
        }.getOrNull()

    /** Keep the phone's complete v2 profile, including empty/deleted profiles and revisions. */
    private fun validatedProfile(payload: WearCalibrationPayload): String? {
        val json = payload.mirrorProfileJson ?: return null
        if (json.toByteArray(Charsets.UTF_8).size !in 1..WearCalibrationPayload.MAX_MIRROR_PROFILE_BYTES) return null
        val root = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return null
        val sensor = root.optString("sensorId")
        if (root.optInt("version") != 2 || root.optString("units") !in setOf("mg/dL", "mmol/L") ||
            root.optLong("revision", -1L) < 0L || root.optLong("createdAt", -1L) != root.optLong("revision") ||
            root.optJSONArray("calibrations") == null || !SensorIdentity.isUsableSensorId(sensor) ||
            !SensorIdentity.sharesCalibrations(payload.sensorId, sensor)
        ) return null
        return json
    }

    /** @return whether the exact Clone profile changed, not merely its wire revision. */
    @Synchronized
    fun update(next: WearCalibrationPayload): Boolean {
        if (next.sensorId.isBlank()) return false
        restoreLocked()
        val key = keyOf(next.sensorId)
        val current = payloads[key]
        if (current != null && next.revision < current.revision) return false
        // The extra profile participates in the same revision/alias acceptance as
        // the display data. A newer legacy payload makes its old profile unknown,
        // never an inferred deletion. A duplicate base packet cannot erase a v5 reply.
        val base = next.copy(mirrorProfileJson = null)
        val duplicateProfile = current?.takeIf {
            it.copy(mirrorProfileJson = null) == base
        }?.mirrorProfileJson
        val profile = duplicateProfile ?: validatedProfile(next)?.takeIf { proposed ->
            // Wire revisions and the phone's own profile revisions have different
            // purposes. Never let a delayed, older profile become our new source.
            val previous = current?.mirrorProfileJson
            previous == null || org.json.JSONObject(proposed).optLong("revision") >=
                org.json.JSONObject(previous).optLong("revision")
        }
        val accepted = base.copy(mirrorProfileJson = profile)
        // A sensor whose driver was replaced has a second record, and its payload ends here. Revisions
        // come from the phone's clock, so after a correction they cannot tell which of the two is newer.
        val replacedEntries = payloads.entries.filter { it.key != key && replaces(accepted, it.value) }
        val replaced = replacedEntries.isNotEmpty()
        val replacedProfile = replacedEntries.any { it.value.mirrorProfileJson != null }
        payloads.entries.removeAll { it.key != key && replaces(accepted, it.value) }
        val displayChanged = replaced || current?.copy(revision = next.revision, mirrorProfileJson = null) != base
        val profileChanged = current?.mirrorProfileJson != profile || replacedProfile
        payloads[key] = accepted
        revision = next.revision
        runCatching {
            val prefs = Applic.app?.getSharedPreferences(PREFS, android.content.Context.MODE_PRIVATE) ?: return@runCatching
            val edit = prefs.edit()
            stored(prefs).forEach { (prefKey, old) ->
                if (replaces(accepted, old)) edit.remove(prefKey).remove(PROFILE_KEY + prefKey)
            }
            val prefKey = "$KEY.$key"
            edit.putString(prefKey, encodeStored(base))
            if (profile == null) edit.remove(PROFILE_KEY + prefKey)
            else edit.putString(PROFILE_KEY + prefKey, encodeStored(accepted))
            if (profileChanged) {
                check(edit.commit()) { "Could not persist exact Clone calibration profile" }
            } else edit.apply()
        }.onFailure { Log.stack("SyncedWearCalibration", "persist", it) }
        // A managed driver that integrates the calibration has to replay its
        // history when the anchors move, exactly as CalibrationManager makes it
        // do on the phone. Without this the watch kept serving readings fitted
        // against the anchor set it started with.
        runCatching {
            tk.glucodata.drivers.ManagedSensorRuntime.notifyUserCalibrationRevisionChanged(next.revision)
        }.onFailure { Log.stack("SyncedWearCalibration", "notify drivers", it) }
        // The phone resends these anchors with its reading tail. A new wire revision
        // still participates in ordering, but it does not by itself change the display.
        if (displayChanged) UiRefreshBus.requestSyncedDataRefresh()
        if (profileChanged) UiRefreshBus.requestStatusRefresh()
        return profileChanged
    }

    private fun encodeStored(payload: WearCalibrationPayload): String =
        android.util.Base64.encodeToString(WearCalibrationPayload.encode(payload), android.util.Base64.NO_WRAP)

    internal fun mirrorProfileSensorIds(): Array<String> {
        restoreLocked()
        return payloads.values.filter { it.mirrorProfileJson != null }.map { it.sensorId }.distinct().toTypedArray()
    }

    internal fun exportMirrorProfile(sensorId: String): String? {
        if (!SensorIdentity.isUsableSensorId(sensorId)) return null
        restoreLocked()
        val payload = selectPayload(payloads.values, sensorId, null) ?: return null
        val profile = payload.mirrorProfileJson ?: return null
        val root = org.json.JSONObject(profile)
        val rows = root.getJSONArray("calibrations")
        fun hasCalibration(raw: Boolean): Boolean {
            val anchors = if (raw) payload.raw.anchorsMgdl else payload.auto.anchorsMgdl
            val integrated = if (raw) payload.rawIntegration.anchorsMgdl else payload.autoIntegration.anchorsMgdl
            return anchors.isNotEmpty() || integrated.isNotEmpty() ||
                (root.optBoolean(if (raw) "rawEnabled" else "autoEnabled", true) &&
                    (0 until rows.length()).any { i ->
                        rows.optJSONObject(i)?.let { it.optBoolean("isEnabled", true) && it.optBoolean("isRawMode") == raw } == true
                    })
        }
        // A Clone follower may have no managed BLE driver. Integrated or already
        // corrected data cannot be identified as stock there from the manual
        // profile, so refuse that source lane rather than applying a fit twice.
        // An enabled integration option with no actual calibration is harmless.
        for (raw in listOf(false, true)) {
            if (!hasCalibration(raw)) continue
            if (payload.valuesPrecalibrated || payload.overwriteSensorValues ||
                integratedByDriver(payload, raw) ||
                tk.glucodata.drivers.ManagedSensorRuntime.integratesUserCalibration(sensorId, raw)) return null
        }
        return profile
    }

    private fun replaces(next: WearCalibrationPayload, old: WearCalibrationPayload): Boolean =
        SensorIdentity.sharesCalibrations(old.sensorId, next.sensorId)

    override fun hasActiveCalibration(isRawMode: Boolean, sensorId: String?): Boolean {
        val current = matchingPayload(sensorId) ?: return false
        return mode(current, isRawMode).anchorsMgdl.isNotEmpty()
    }

    /**
     * Corrects a reading with the phone's anchors and settings, using the same
     * computation the phone runs.
     *
     * This used to return the value untouched, because sync2 corrected values
     * before sending them. That left the watch unable to correct anything it read
     * itself, so taking the sensor over dropped the display straight back to raw
     * numbers. Both devices now store raw and correct here.
     */
    override fun getCalibratedValue(
        value: Float,
        timestamp: Long,
        isRawMode: Boolean,
        emitDiagnostics: Boolean,
        sensorId: String?,
    ): Float {
        val current = matchingPayload(sensorId) ?: return value
        // Older phones corrected on the way out; correcting again would double it.
        if (current.valuesPrecalibrated || current.overwriteSensorValues) return value
        if (!value.isFinite() || value <= 0f) return value
        val watchUnitMgdlPerUnit = if (runCatching { Applic.unit == 1 }.getOrDefault(false)) MGDL_PER_MMOL else 1f
        return calibrateWithPayload(value, timestamp, isRawMode, watchUnitMgdlPerUnit, current)
    }

    /** Pure seam used to pin phone/watch unit parity without Android state. */
    internal fun calibrateWithPayload(
        value: Float,
        timestamp: Long,
        isRawMode: Boolean,
        watchUnitMgdlPerUnit: Float,
        payload: WearCalibrationPayload,
    ): Float {
        val anchors = mode(payload, isRawMode).anchorsMgdl
        if (anchors.isEmpty() || !value.isFinite() || value <= 0f) return value
        // The phone's managed driver folded the fit into the value it stored for
        // this lane, and CalibrationManager leaves such a value alone. Applying
        // the anchors here as well showed the watch a second correction of an
        // already corrected reading — 7,8 on the phone read 7,4 here.
        if (integratedByDriver(payload, isRawMode)) return value
        val points = pointsOf(mode(payload, isRawMode), payload.sourceUnitMgdlPerUnit.toFloat())
        if (points.isEmpty()) return value
        val tuning = if (isRawMode) payload.rawTuning else payload.tuning
        val resolved = tk.glucodata.data.calibration.CalibrationMath.resolvePointsForTimestamp(
            allPoints = points,
            targetTimestamp = timestamp,
            earliestPoint = points.firstOrNull(),
            tuning = tuning,
        )
        if (resolved.isEmpty()) return value
        return evaluate(value, timestamp, watchUnitMgdlPerUnit, payload, tuning, resolved)
    }

    /**
     * The watch's side of a driver that folds calibration into what it stores.
     *
     * Called by the managed driver before it writes a reading, exactly as the
     * phone's CalibrationManager is. Without it the watch wrote stock values for
     * as long as it owned the sensor, and both devices then showed them as
     * corrected — the reason a calibration entered at 5,1 → 3,4 left 5,1 on
     * screen.
     *
     * Uses [WearCalibrationPayload.autoIntegration]: the phone's own anchors,
     * rebased onto the stock values behind them. An empty set means the phone
     * does not integrate this lane either, and the driver's values are left
     * alone — display-time correction handles those.
     */
    override fun getIntegratedCalibratedSeries(
        values: FloatArray,
        timestamps: LongArray,
        isRawMode: Boolean,
        sensorId: String?,
    ): FloatArray {
        if (values.size != timestamps.size || values.isEmpty()) return values.copyOf()
        val payload = matchingPayload(sensorId) ?: return values.copyOf()
        val watchUnit = if (runCatching { Applic.unit == 1 }.getOrDefault(false)) MGDL_PER_MMOL else 1f
        return integrateWithPayload(values, timestamps, isRawMode, watchUnit, payload)
    }

    /** Pure seam for [getIntegratedCalibratedSeries]; see [calibrateWithPayload]. */
    internal fun integrateWithPayload(
        values: FloatArray,
        timestamps: LongArray,
        isRawMode: Boolean,
        watchUnitMgdlPerUnit: Float,
        payload: WearCalibrationPayload,
    ): FloatArray {
        val points = pointsOf(
            if (isRawMode) payload.rawIntegration else payload.autoIntegration,
            payload.sourceUnitMgdlPerUnit.toFloat(),
        )
        if (points.isEmpty()) return values.copyOf()
        val tuning = if (isRawMode) payload.rawTuning else payload.tuning
        return FloatArray(values.size) { index ->
            val value = values[index]
            if (!value.isFinite() || value <= 0f) {
                value
            } else {
                // CalibrationManager.evaluateCalibratedSeries narrows the anchor
                // set per reading only when past history is locked; otherwise
                // every reading is fitted against all of them. Reproduce that
                // choice, or the watch and the phone disagree on old readings.
                val resolved = if (tuning.lockPastHistory) {
                    tk.glucodata.data.calibration.CalibrationMath.resolvePointsForTimestamp(
                        allPoints = points,
                        targetTimestamp = timestamps[index],
                        earliestPoint = points.firstOrNull(),
                        tuning = tuning,
                    )
                } else {
                    points
                }
                if (resolved.isEmpty()) {
                    value
                } else {
                    evaluate(value, timestamps[index], watchUnitMgdlPerUnit, payload, tuning, resolved)
                }
            }
        }
    }

    private fun pointsOf(
        mode: WearCalibrationMode,
        sourceScale: Float,
    ): List<tk.glucodata.data.calibration.CalPoint> {
        val anchors = mode.anchorsMgdl
        val points = ArrayList<tk.glucodata.data.calibration.CalPoint>(anchors.size / 3)
        var offset = 0
        while (offset + 2 < anchors.size) {
            points.add(
                tk.glucodata.data.calibration.CalPoint(
                    x = anchors[offset] / sourceScale,
                    y = anchors[offset + 1] / sourceScale,
                    timestamp = anchors[offset + 2].toLong(),
                ),
            )
            offset += 3
        }
        return points.sortedBy { it.timestamp }
    }

    /** The shared computation, in the unit the phone fitted the anchors in. */
    private fun evaluate(
        value: Float,
        timestamp: Long,
        watchUnitMgdlPerUnit: Float,
        payload: WearCalibrationPayload,
        tuning: tk.glucodata.data.calibration.CalibrationTuning,
        resolved: List<tk.glucodata.data.calibration.CalPoint>,
    ): Float {
        val sourceScale = payload.sourceUnitMgdlPerUnit.toFloat()
        val sourceValue = value * watchUnitMgdlPerUnit / sourceScale
        val computation = tk.glucodata.data.calibration.CalibrationMath.computeAlgorithm(
            algorithm = tuning.algorithm,
            targetValue = sourceValue.toDouble(),
            targetTimestamp = timestamp,
            points = resolved,
            tuning = tuning,
        )
        val correctedSource = tk.glucodata.data.calibration.CalibrationMath.sanitizeCalibratedValue(
            computation.prediction,
            sourceValue,
        )
        val finalSource = if (tuning.applyToPast) {
            correctedSource
        } else {
            tk.glucodata.data.calibration.CalibrationMath.applyPastPolicy(
                originalValue = sourceValue,
                calibratedValue = correctedSource,
                targetTimestamp = timestamp,
                points = resolved,
            )
        }
        if (!finalSource.isFinite() || finalSource <= 0f) return value
        return (finalSource * sourceScale / watchUnitMgdlPerUnit).toFloat()
    }

    override fun getIntegratedCalibrationFingerprint(sensorId: String?, isRawMode: Boolean): Long {
        val payload = matchingPayload(sensorId) ?: return 0L
        val anchors = if (isRawMode) payload.rawIntegration else payload.autoIntegration
        var hash = payload.revision
        anchors.anchorsMgdl.forEach { hash = hash * 31L + java.lang.Double.doubleToRawLongBits(it) }
        return hash
    }

    override fun shouldHideInitialWhenCalibrated(): Boolean {
        restoreLocked()
        return payloads.values.any { it.hideInitialWhenCalibrated }
    }

    override fun getActiveCalibrationAnchors(sensorId: String?, isRawMode: Boolean): DoubleArray {
        val current = matchingPayload(sensorId) ?: return DoubleArray(0)
        // Canonical mg/dL, exactly like CalibrationManager on the phone: the
        // callers convert to the display unit themselves. Converting here too
        // divided every anchor twice, so a 3.0 mmol calibration was listed as
        // "0,2".
        return mode(current, isRawMode).anchorsMgdl.copyOf()
    }

    override fun getRevision(): Long {
        restoreLocked()
        return revision
    }

    private fun mode(payload: WearCalibrationPayload, isRawMode: Boolean): WearCalibrationMode =
        if (isRawMode) payload.raw else payload.auto

    private fun integratedByDriver(payload: WearCalibrationPayload, isRawMode: Boolean): Boolean =
        if (isRawMode) payload.rawIntegratedByDriver else payload.autoIntegratedByDriver

    internal fun matchingPayload(sensorId: String?): WearCalibrationPayload? {
        restoreLocked()
        return selectPayload(payloads.values, sensorId, resolveMainSensorId())
    }

    private fun resolveMainSensorId(): String? =
        runCatching { SensorIdentity.resolveMainSensor() }.getOrNull()

    /**
     * Picks the payload for a reading: the sensor the caller named, else the device's own main
     * sensor. With no sensor context at all only a single payload is unambiguous — choosing the
     * highest revision is how a second sensor got the first one's calibration (direction.md §6 Q2).
     * Pure, so the choice is testable on its own.
     */
    internal fun selectPayload(
        candidates: Collection<WearCalibrationPayload>,
        requestedSensorId: String?,
        mainSensorId: String?,
    ): WearCalibrationPayload? {
        if (candidates.isEmpty()) return null
        val requested = requestedSensorId?.trim()?.takeIf { it.isNotEmpty() }
            ?: mainSensorId?.trim()?.takeIf { it.isNotEmpty() }
        if (requested == null) return candidates.singleOrNull()
        return candidates.firstOrNull { keyOf(it.sensorId) == keyOf(requested) }
            // An identity match: the phone may name the sensor differently from the id the caller holds.
            ?: candidates.firstOrNull { SensorIdentity.matches(it.sensorId, requested) }
            // Another record of the same sensor (its driver was replaced) shares its calibrations.
            ?: candidates.firstOrNull { SensorIdentity.sharesCalibrations(it.sensorId, requested) }
    }
}
