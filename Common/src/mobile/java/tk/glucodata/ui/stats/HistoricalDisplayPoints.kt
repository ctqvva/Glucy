package tk.glucodata.ui.stats

import tk.glucodata.Applic
import tk.glucodata.Natives
import tk.glucodata.SensorIdentity
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.calibration.CalibrationManager
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.drivers.ManagedSensorViewModeStore
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.ui.DisplayValueResolver
import tk.glucodata.ui.util.GlucoseFormatter

/** Same calibrated/recorded display history for statistics and journal recall, returned in mg/dL. */
internal fun historicalDisplayPoints(
    history: List<GlucosePoint>,
    viewMode: Int,
    unit: GlucoseUnit,
    activeSerial: String?,
    sensorViewModes: Map<String?, Int> = resolveHistoricalSensorViewModes(history, viewMode, activeSerial),
): List<GlucosePoint> {
    val isMmol = unit == GlucoseUnit.MMOL
    val hideInitialWhenCalibrated = CalibrationManager.shouldHideInitialWhenCalibrated()
    val sensorSerial = activeSerial ?: history.firstOrNull()?.sensorSerial
    val calibratedDisplayValues = arrayOfNulls<Float>(history.size)
    val recordedIndices = BooleanArray(history.size)

    run {
        history.withIndex()
            .groupBy { indexedPoint -> indexedPoint.value.sensorSerial ?: sensorSerial }
            .forEach { (pointSensorSerial, indexedPoints) ->
                val pointViewMode = sensorViewModes[pointSensorSerial] ?: viewMode
                val isRawMode = pointViewMode == 1 || pointViewMode == 3
                if (pointSensorSerial == null || !CalibrationManager.hasActiveCalibration(isRawMode, pointSensorSerial)) {
                    return@forEach
                }
                val samples = indexedPoints.map { indexedPoint ->
                    val point = indexedPoint.value
                    val baseValue = if (isRawMode) point.rawValue else point.value
                    CalibrationManager.CalibrationSample(
                        value = GlucoseFormatter.displayFromMgDl(baseValue, isMmol),
                        timestamp = point.timestamp
                    )
                }
                val calibratedSeries = CalibrationManager.getCalibratedSeries(
                    samples = samples,
                    isRawMode = isRawMode,
                    emitDiagnostics = false,
                    sensorIdOverride = pointSensorSerial
                )
                indexedPoints.forEachIndexed { localIndex, indexedPoint ->
                    val calibrated = calibratedSeries[localIndex]
                    if (calibrated.isFinite() && calibrated > 0f) {
                        calibratedDisplayValues[indexedPoint.index] = calibrated
                    }
                }
            }

        // A reading whose displayed value was recorded overrides the series
        // recomputed above: the statistic has to describe what was on screen,
        // not what today's calibration would have made of it — in whichever
        // lane it was shown. Gating it by the lane selected now (#499) let a
        // raw/auto switch re-derive every minute recorded in the other lane,
        // so the statistics moved with the toggle and with any calibration
        // added afterwards, which is the one thing a record must not do.
        //
        // Converted, because the two sides are not in the same unit.
        // [calibratedDisplayValues] holds display units — it is filled from
        // `getCalibratedSeries` over samples that were themselves converted
        // with `displayFromMgDl`. A recorded main value is mg/dL, matching how
        // readings are stored. Assigning it straight in put 292 where 16.2
        // belonged, `DisplayValueResolver` rejected the implausible result,
        // and `mapIndexedNotNull` below dropped the point — so every reading
        // that had a record silently vanished from the statistics and only
        // the unsealed last hour survived. Harmless while the record was
        // sparse enough to almost never fire; total once coverage was fixed.
        history.forEachIndexed { index, point ->
            point.sealedDisplayValue
                ?.takeIf { it.isFinite() && it > 0f }
                ?.let {
                    calibratedDisplayValues[index] = GlucoseFormatter.displayFromMgDl(it, isMmol)
                    recordedIndices[index] = true
                }
        }
    }

    return history.mapIndexedNotNull { index, point ->
        val pointSensorSerial = point.sensorSerial ?: sensorSerial
        val pointViewMode = sensorViewModes[pointSensorSerial] ?: viewMode
        val displayAutoValue = GlucoseFormatter.displayFromMgDl(point.value, isMmol)
        val displayRawValue = GlucoseFormatter.displayFromMgDl(point.rawValue, isMmol)
        val calibratedDisplayValue = calibratedDisplayValues[index]
        val primaryValueMgDl = resolvePrimaryStatsValueMgDl(
            displayAutoValue = displayAutoValue,
            displayRawValue = displayRawValue,
            viewMode = pointViewMode,
            unit = unit,
            calibratedDisplayValue = calibratedDisplayValue,
            hideInitialWhenCalibrated = calibratedDisplayValue != null && hideInitialWhenCalibrated,
            calibratedIsRecorded = recordedIndices[index]
        )
        if (primaryValueMgDl == null || !primaryValueMgDl.isFinite() || primaryValueMgDl <= 0f) {
            null
        } else {
            point.copy(value = primaryValueMgDl, rawValue = primaryValueMgDl)
        }
    }
}

internal fun resolveViewModeOrNull(serial: String): Int? {
    ManagedSensorRuntime.resolveUiSnapshot(serial, serial)?.let { managedSnapshot ->
        return managedSnapshot.viewMode
    }
    if (SensorIdentity.hasNativeSensorBacking(serial)) {
        val nativeMode = try {
            val snapshot = Natives.getSensorUiSnapshot(serial)
            if (snapshot != null && snapshot.size >= 2) snapshot[1].toInt() else null
        } catch (_: Throwable) {
            null
        }
        if (nativeMode != null) return nativeMode.coerceIn(0, 3)
    }
    return SensorIdentity.resolveRoomQuerySensorIds(serial)
        .asSequence()
        .mapNotNull { candidate -> ManagedSensorViewModeStore.readOrNull(Applic.app, candidate) }
        .firstOrNull()
        ?: ManagedSensorViewModeStore.readOrNull(Applic.app, serial)
}

internal fun resolveHistoricalSensorViewModes(
    history: List<GlucosePoint>,
    activeViewMode: Int,
    activeSerial: String?
): Map<String?, Int> {
    val sensorIds = LinkedHashSet<String?>()
    history.forEach { point -> sensorIds.add(point.sensorSerial ?: activeSerial) }
    return sensorIds.associateWith { sensorId ->
        resolveHistoricalSensorViewMode(sensorId, activeViewMode, activeSerial)
    }
}

private fun resolveHistoricalSensorViewMode(sensorId: String?, activeViewMode: Int, activeSerial: String?): Int {
    if (sensorId.isNullOrBlank()) return activeViewMode.coerceIn(0, 3)
    val isImported = sensorId == HistoryRepository.IMPORTED_SENSOR_SERIAL ||
        sensorId == "imported" || sensorId == "unknown"
    val hasRawCalibration = CalibrationManager.hasCalibrationPointsForMode(
        isRawMode = true,
        sensorIdOverride = sensorId
    )
    val hasAutoCalibration = CalibrationManager.hasCalibrationPointsForMode(
        isRawMode = false,
        sensorIdOverride = sensorId
    )
    return HistoricalSensorModePolicy.resolve(
        activeViewMode = activeViewMode,
        isImported = isImported,
        resolvedStoredMode = if (isImported) null else resolveViewModeOrNull(sensorId),
        hasRawCalibration = hasRawCalibration,
        hasAutoCalibration = hasAutoCalibration,
        matchesActiveSensor = !activeSerial.isNullOrBlank() && SensorIdentity.matches(sensorId, activeSerial)
    )
}

private fun resolvePrimaryStatsValueMgDl(
    displayAutoValue: Float,
    displayRawValue: Float,
    viewMode: Int,
    unit: GlucoseUnit,
    calibratedDisplayValue: Float?,
    hideInitialWhenCalibrated: Boolean,
    calibratedIsRecorded: Boolean = false
): Float? {
    val isMmol = unit == GlucoseUnit.MMOL
    val displayValues = DisplayValueResolver.resolve(
        autoValue = displayAutoValue,
        rawValue = displayRawValue,
        viewMode = viewMode,
        isMmol = isMmol,
        calibratedValue = calibratedDisplayValue,
        hideInitialWhenCalibrated = hideInitialWhenCalibrated,
        calibratedIsRecorded = calibratedIsRecorded
    )
    val primaryDisplayValue = displayValues.primaryValue
    if (!primaryDisplayValue.isFinite() || primaryDisplayValue <= 0f) {
        return null
    }
    return if (isMmol) GlucoseFormatter.mmolToMg(primaryDisplayValue) else primaryDisplayValue
}
