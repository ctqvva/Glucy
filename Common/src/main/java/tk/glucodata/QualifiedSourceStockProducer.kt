package tk.glucodata

import kotlin.math.abs

/**
 * Select qualified *source* rows at the same Room boundary as the ordinary
 * sync path, without changing its gate. Native corroboration is deliberately
 * a check, never a fallback for absent Room data, a foreign source, or raw.
 */
internal object QualifiedSourceStockProducer {
    fun select(
        rows: List<GlucosePoint>,
        nativeSamples: LongArray?,
        storageSensorId: String,
        fromMs: Long,
        throughMs: Long,
        calibration: WearCalibrationPayload,
        resolvePhoneMgdl: (Float, Long) -> Float,
    ): List<QualifiedSourceStock.Sample> {
        val profile = QualifiedSourceStock.profileIdentity(calibration) ?: return emptyList()
        if (nativeSamples == null || nativeSamples.size % 3 != 0 ||
            !SensorIdentity.isUsableSensorId(storageSensorId)
        ) return emptyList()
        val native = hashMapOf<Long, Long>()
        val conflicts = hashSetOf<Long>()
        for (i in nativeSamples.indices step 3) {
            val sec = nativeSamples[i]
            val previous = native.put(sec, nativeSamples[i + 1])
            if (previous != null && previous != nativeSamples[i + 1]) conflicts += sec
        }
        // Exactly the Room storage identity, not a sensor with a similar short
        // suffix and not whichever sensor happens to be primary.
        return rows.asSequence()
            .filter { it.timestamp in fromMs..throughMs }
            .filter { it.sensorStockRow && it.sensorSerial?.equals(storageSensorId, ignoreCase = true) == true }
            .filter { QualifiedSourceStock.stockInQualifiedBand(it.value) }
            .mapNotNull { point ->
                val sec = point.timestamp / 1000L
                val witness = native[sec] ?: return@mapNotNull null
                if (sec in conflicts || witness !in 100L..200L ||
                    abs(witness / 10f - point.value) > .5001f
                ) return@mapNotNull null
                val resolved = resolvePhoneMgdl(point.value, point.timestamp)
                val sample = QualifiedSourceStock.qualify(point.timestamp, point.value, resolved, true)
                    ?: return@mapNotNull null
                // Match the exact projection that the declared phone profile
                // describes, not a display-only smoothing or alternate raw lane.
                val receiver = SyncedWearCalibrationProvider.calibrateWithPayload(
                    sample.stockMgdl, sample.timestampMs, false, 1f, calibration,
                )
                sample.takeIf { QualifiedSourceStock.matchesResolved(it, profile, profile, receiver) }
            }
            .sortedBy { it.timestampMs }
            .groupBy { it.timestampMs }
            .values.mapNotNull { candidates -> candidates.distinct().singleOrNull() }
    }
}
