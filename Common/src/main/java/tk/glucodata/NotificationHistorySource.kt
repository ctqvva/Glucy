package tk.glucodata

import android.util.Log
import java.util.TreeMap

object NotificationHistorySource {
    private const val TAG = "NotifyHistory"
    private const val MGDL_PER_MMOL = 18.0182f

    @JvmStatic
    fun resolveSensorSerial(preferredSerial: String? = null): String? {
        val preferred = SensorIdentity.resolveAppSensorId(preferredSerial) ?: preferredSerial
        if (!preferred.isNullOrBlank()) {
            return preferred
        }
        SensorIdentity.resolveMainSensor()
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }
        return Natives.activeSensors()
            ?.mapNotNull { SensorIdentity.resolveAppSensorId(it) ?: it }
            ?.firstOrNull { !it.isNullOrBlank() }
    }

    @JvmStatic
    fun getDisplayHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String? = null): List<GlucosePoint> {
        return loadHistory(startTimeMs, isMmol, sensorSerial)
    }

    @JvmStatic
    fun getRawHistory(startTimeMs: Long, sensorSerial: String? = null): List<GlucosePoint> {
        return loadHistory(startTimeMs, false, sensorSerial)
    }

    /** Semantic selected-profile identity, not merely a phone's wire clock. */
    internal fun wearVisualProfileIdentity(sensor: String?): Pair<String, List<Byte>>? {
        if (!QualifiedSourceStock.ENABLED) return null
        if (!Applic.isWearable || sensor.isNullOrBlank()) return null
        val peer = HistorySyncAccess.wearCloneCompanion() ?: return null
        val serial = SensorIdentity.canonicalSensorId(sensor) ?: sensor
        val profile = SyncedWearCalibrationProvider.verifiedQualifiedProfile(serial, peer) ?: return null
        return peer to (QualifiedSourceStock.profileIdentity(profile)?.toList() ?: return null)
    }

    /** Visual-only: qualified readings retain measured Auto stock, never masquerade
     * as native/Room history or a live receipt. The ordinary calibration/smoothing
     * path then applies the same verified profile once. */
    @JvmStatic
    @JvmOverloads
    fun getWearVisualHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String? = null,
                             nowMs: Long = System.currentTimeMillis()): List<GlucosePoint> {
        val ordinary = loadHistory(startTimeMs, isMmol, sensorSerial)
        if (!QualifiedSourceStock.ENABLED || !Applic.isWearable || sensorSerial.isNullOrBlank()) return ordinary
        // Never attach an exceptional reading to the implicit/default native
        // slot when a visual lane has not resolved its sensor identity.
        val serial = resolveSensorSerial(sensorSerial) ?: return ordinary
        // The qualified representation carries an Auto measurement only. A
        // Raw-primary view must not apply its separate fit to that value.
        val mode = CurrentDisplaySource.resolveViewModeForSensor(serial)
        if (mode == 1 || mode == 3) return ordinary
        val local = runCatching { SensorOwnershipRuntime.readsLocally(serial) }.getOrDefault(true)
        val revision = CalibrationAccess.getRevision()
        val identity = wearVisualProfileIdentity(serial) ?: return ordinary
        val divisor = if (isMmol) MGDL_PER_MMOL else 1f
        val qualified = WearQualifiedStockTransfer.history(serial, startTimeMs, nowMs, nowMs).filter { row ->
            // The ordinary display provider must actually have the same fit
            // available, not its error/missing-profile stock fallback.
            val rendered = CalibrationAccess.getCalibratedValue(
                row.stockMgdl / divisor, row.timestampMs, false, false, serial
            ) * divisor
            GlucoseValuePlausibility.isPlausibleMgdl(rendered) &&
                kotlin.math.abs(rendered - row.resolvedMgdl) <= 0.0501f
        }
        if (revision != CalibrationAccess.getRevision() ||
            wearVisualProfileIdentity(serial) != identity ||
            local != runCatching { SensorOwnershipRuntime.readsLocally(serial) }.getOrDefault(true)) return ordinary
        return mergeQualifiedVisualHistory(ordinary, qualified, serial, isMmol, local)
    }

    /** Native/Room timestamps may be minute-aligned versions of the same
     * measurement. Preserve them on collision; never move a qualified time. */
    internal fun mergeQualifiedVisualHistory(
        ordinary: List<GlucosePoint>,
        qualified: List<QualifiedSourceStock.Sample>,
        serial: String,
        isMmol: Boolean,
        localOwner: Boolean
    ): List<GlucosePoint> {
        if (qualified.isEmpty()) return ordinary
        val occupied = ordinary.mapTo(HashSet()) { it.timestamp / 60_000L }
        val newestOrdinary = ordinary.maxOfOrNull { it.timestamp } ?: Long.MIN_VALUE
        val divisor = if (isMmol) MGDL_PER_MMOL else 1f
        val added = qualified.asSequence().filter {
            it.timestampMs / 60_000L !in occupied &&
                (!localOwner || it.timestampMs < newestOrdinary)
        }.map { sample ->
            GlucosePoint(sample.timestampMs, sample.stockMgdl / divisor, 0f).also {
                it.sensorSerial = serial
            }
        }.toList()
        return (ordinary + added).sortedBy { it.timestamp }
    }

    private fun loadHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint> {
        val roomHistory = loadRoomHistory(startTimeMs, isMmol, sensorSerial)?.takeIf { it.isNotEmpty() }
        if (roomHistory != null) {
            // On the phone Room is authoritative. On the companion it only ever
            // holds what arrived live while the app was running, so returning it
            // hid the WearSync2 backfill sitting in native storage — the watch
            // showed a few hours of a full day. Merge instead of shadowing.
            if (!Applic.isWearable) return roomHistory
            val nativeHistory = loadNativeHistory(startTimeMs, isMmol, sensorSerial)
            if (nativeHistory.isEmpty()) return roomHistory
            // Key by minute: the two sources timestamp the same reading
            // differently (native is minute-aligned, Room keeps the arrival
            // millisecond), which listed one reading two or three times.
            val merged = TreeMap<Long, GlucosePoint>()
            fun minuteOf(timestamp: Long) = timestamp / 60_000L
            nativeHistory.forEach { merged[minuteOf(it.timestamp)] = it }
            roomHistory.forEach { point ->
                val key = minuteOf(point.timestamp)
                val existing = merged[key]
                if (existing == null || shouldReplace(existing, point)) merged[key] = point
            }
            return merged.values.sortedBy { it.timestamp }
        }
        return loadNativeHistory(startTimeMs, isMmol, sensorSerial)
    }

    private fun loadNativeHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint> {

        val startSec = startTimeMs / 1000L
        val resolvedSerial = resolveSensorSerial(sensorSerial)
        if (resolvedSerial.isNullOrBlank()) {
            return emptyList()
        }
        if (!SensorIdentity.shouldUseNativeHistorySync(resolvedSerial)) {
            return emptyList()
        }
        // Keep the preferred record authoritative when it has data. A migrated
        // managed id can instead point at an empty shell while its registered
        // legacy alias still holds the readings. Do not invent suffix aliases
        // or combine competing records with different algorithm revisions.
        val names = sequence {
            yield(resolvedSerial)
            yieldAll(SensorIdentity.resolveNativeHistorySensorNames(resolvedSerial).filter { it != resolvedSerial })
        }
        for (name in names) {
            val history = try {
                Natives.getGlucoseHistoryForSensor(name, startSec)
            } catch (t: Throwable) {
                Log.w(TAG, "loadHistory($name, $startSec) failed", t)
                null
            } ?: continue
            val points = nativePoints(history, isMmol, resolvedSerial, Applic.isWearable)
            if (points.isNotEmpty()) return points
        }
        return emptyList()
    }

    internal fun nativePoints(
        history: LongArray, isMmol: Boolean, sensorId: String, wear: Boolean,
    ): List<GlucosePoint> {
        val orderedPoints = TreeMap<Long, GlucosePoint>()
        for (i in history.indices step 3) {
            if (i + 2 >= history.size) break

            val timestamp = history[i] * 1000L
            var value = history[i + 1] / 10f
            var rawValue = history[i + 2] / 10f
            if (value <= 0f && rawValue <= 0f) continue

            if (isMmol) {
                value /= MGDL_PER_MMOL
                rawValue /= MGDL_PER_MMOL
            }

            val candidate = GlucosePoint(timestamp, value, rawValue)
            // The JNI array is per sensor. Keep that identity when the chart
            // appends a live sample, or the filter sees a false sensor change.
            candidate.sensorSerial = sensorId
            if (wear) {
                WearSealedDisplayStore.lookup(sensorId, timestamp)?.let { sealed ->
                    candidate.sealedDisplayValue = if (isMmol) sealed.displayMgdl / MGDL_PER_MMOL else sealed.displayMgdl
                    candidate.sealedDisplayViewMode = sealed.viewMode
                }
            }
            val existing = orderedPoints[timestamp]
            if (existing == null || shouldReplace(existing, candidate)) {
                orderedPoints[timestamp] = candidate
            }
        }
        return ArrayList(orderedPoints.values)
    }

    private fun loadRoomHistory(startTimeMs: Long, isMmol: Boolean, sensorSerial: String?): List<GlucosePoint>? {
        val resolvedSerial = resolveSensorSerial(sensorSerial) ?: return null
        return HistoryRepositoryAccess.getHistoryForSensor(resolvedSerial, startTimeMs, isMmol)
    }

    private fun shouldReplace(existing: GlucosePoint, candidate: GlucosePoint): Boolean {
        val existingScore = score(existing)
        val candidateScore = score(candidate)
        if (candidateScore != existingScore) {
            return candidateScore > existingScore
        }
        return candidate.value >= existing.value
    }

    private fun score(point: GlucosePoint): Int {
        var score = 0
        if (point.value > 0f) score += 1
        if (point.rawValue > 0f) score += 2
        return score
    }
}
