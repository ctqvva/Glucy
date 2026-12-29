package tk.glucodata

import java.io.File

/**
 * Reuse the authenticated Clone sender, exact existing profile transfer, and
 * the same typed record/store as Wear. This path does not masquerade as an
 * ordinary native poll or renew a BLE/ownership proof.
 */
internal object QualifiedCloneStockBridge {
    private const val HORIZON_MS = 15L * 24L * 60L * 60L * 1000L

    private fun store(): QualifiedSourceStockHistory? =
        Applic.app?.filesDir?.let { QualifiedSourceStockHistory(File(it, "qualified-source-history")) }

    private fun mobileProfile(serial: String, wireSensorId: String = serial): WearCalibrationPayload? {
        if (Applic.isWearable || !CalibrationAccess.isCalibrationStateLoaded() ||
            SensorIdentity.resolveRoomStorageSensorId(serial) == null
        ) return null
        val revision = CalibrationAccess.getRevision()
        val exported = CalibrationProfileAccess.exportWearCloneProfileForSensorAsJson(serial) ?: return null
        val payload = WearSync2.calibrationPayload(serial, 0).copy(
            sensorId = wireSensorId, mirrorProfileJson = exported,
        )
        return payload.takeIf { CalibrationAccess.getRevision() == revision && QualifiedSourceStock.profileIdentity(it) != null }
    }

    private fun validator(
        serial: String, profile: WearCalibrationPayload, digest: ByteArray,
    ): (QualifiedSourceStock.Sample) -> Boolean = { row ->
        val scale = if (Applic.unit == 1) 18.0182f else 1f
        val resolved = CalibrationAccess.resolveStockForUpload(row.stockMgdl / scale, row.timestampMs, serial) * scale
        QualifiedSourceStock.matchesResolved(row, digest, QualifiedSourceStock.profileIdentity(profile), resolved)
    }

    fun exportBatches(serial: String): Array<ByteArray> {
        if (!QualifiedSourceStock.ENABLED || !Applic.isWearable || SensorOwnershipRuntime.readsLocally(serial) ||
            CloneSensorRegistry.isCloneSensor(serial)
        ) return emptyArray()
        val node = HistorySyncAccess.wearCloneCompanion() ?: return emptyArray()
        val profile = SyncedWearCalibrationProvider.verifiedQualifiedProfile(serial, node) ?: return emptyArray()
        val digest = QualifiedSourceStock.profileIdentity(profile) ?: return emptyArray()
        val now = System.currentTimeMillis()
        val typedReceipt = WearQualifiedStockTransfer.acceptedTerminal(serial, now)
        val ordinaryReceipt = HistorySyncAccess.normalCompanionReceipt(serial)
        val sourceProof = listOfNotNull(typedReceipt, ordinaryReceipt).maxOrNull() ?: return emptyArray()
        if (!WearLiveTimeWindow.isFresh(sourceProof, now, Notify.glucosetimeout)) return emptyArray()
        val rows = WearQualifiedStockTransfer.history(serial, now - HORIZON_MS, now)
        // Stable UTC buckets prevent the first expiry in the 15-day window
        // from shifting every subsequent acknowledged batch.
        return rows.groupBy { it.timestampMs / (6L * 3600_000L) }.values
            .flatMap { it.chunked(360) }.takeLast(64).mapNotNull { chunk ->
            val isLive = typedReceipt != null && typedReceipt == sourceProof &&
                chunk.last().timestampMs == typedReceipt
            WearQualifiedStockTransfer.encode(
                QualifiedSourceStock.Batch(profile.sensorId, digest, chunk), isLive,
            )
        }.toTypedArray()
    }

    private val acceptedReceipts = WearCloneRelayReceipts()

    fun canAccept(serial: String, authenticatedSource: String): Boolean =
        QualifiedSourceStock.ENABLED && !Applic.isWearable && authenticatedSource.isNotBlank() &&
            !SensorOwnershipRuntime.readsLocally(serial) &&
            CloneSensorRegistry.qualifiedSourceIdentity(serial) == authenticatedSource

    /** Same primary resolved ingress as other externally acquired readings.
     * Execute outside the native command mutex after rechecking exact
     * source/profile/durability; no synthetic native or BLE publication. */
    private fun dispatchAccepted(
        serial: String, source: String, digest: ByteArray, terminal: QualifiedSourceStock.Sample,
    ) {
        val stamp = terminal.timestampMs
        if (!canAccept(serial, source) || acceptedReceipts.sample(serial, source) != stamp ||
            !WearLiveTimeWindow.isFresh(stamp, System.currentTimeMillis(), Notify.glucosetimeout) ||
            !SensorIdentity.matches(serial, SensorIdentity.resolveMainSensor()) ||
            CurrentDisplaySource.resolveViewModeForSensor(serial) in listOf(1, 3) ||
            !QualifiedSourceStock.sameProfile(digest, mobileProfile(serial)?.let(QualifiedSourceStock::profileIdentity)) ||
            history(serial, stamp, stamp).singleOrNull() != terminal
        ) return
        // Ordinary Room/native readings win overlap, including one accepted
        // while this typed commit was queued for the normal alert ingress.
        if (NotificationHistorySource.getRawHistory(stamp - 60_000L, serial).any {
            it.timestamp / 60_000L == stamp / 60_000L || it.timestamp > stamp
        }) return
        val divisor = if (Applic.unit == 1) 18.0182f else 1f
        val reading = LiveReadingLanes.stock(terminal.stockMgdl / divisor, Float.NaN)
        val resolved = CurrentDisplaySource.resolveIncomingReading(
            reading, Float.NaN, stamp, serial, preferIncomingSample = true,
        ) ?: return
        if (resolved.timeMillis != stamp ||
            !GlucoseValuePlausibility.isPlausibleMgdl(resolved.primaryValue * divisor) ||
            !canAccept(serial, source) || acceptedReceipts.sample(serial, source) != stamp ||
            !QualifiedSourceStock.sameProfile(digest, mobileProfile(serial)?.let(QualifiedSourceStock::profileIdentity))
        ) return
        val generation = runCatching { Natives.lastglucoseForSensor(serial)?.sensorgen2 }.getOrNull() ?: 0
        // Explicit final representation: existing runtime alert/exchange
        // checks still arbitrate realtime ordering and selected primary.
        SuperGattCallback.processExternalCurrentReading(
            serial, LiveReadingLanes.resolved(resolved.primaryValue), resolved.rate, stamp, generation,
        )
    }

    /** The native command has already authenticated this specific, configured
     * receiving Hybrid host and will withhold its ACK if validation or durable
     * commit fails. No sensor registration from a typed payload. */
    fun acceptBatch(data: ByteArray, authenticatedSource: String): Boolean {
        if (!QualifiedSourceStock.ENABLED || Applic.isWearable || authenticatedSource.isBlank()) return false
        val envelope = WearQualifiedStockTransfer.decode(data) ?: return false
        val batch = envelope.batch
        val serial = SensorIdentity.resolveRoomStorageSensorId(batch.sensorId) ?: return false
        val source = CloneSensorRegistry.qualifiedSourceIdentity(serial) ?: return false
        if (source != authenticatedSource || SensorOwnershipRuntime.readsLocally(serial)) return false
        val profile = mobileProfile(serial, batch.sensorId) ?: return false
        val digest = QualifiedSourceStock.profileIdentity(profile) ?: return false
        if (!QualifiedSourceStock.sameProfile(batch.profile, digest)) return false
        val verified = validator(serial, profile, digest)
        if (!batch.samples.all(verified)) return false
        val history = store() ?: return false
        val now = System.currentTimeMillis()
        val typed = QualifiedSourceStock.Batch(serial, digest, batch.samples)
        val terminal = batch.samples.last()
        val commit = history.commit(
            typed, source, now, requalifySameStock = true,
            liveEndMs = terminal.timestampMs.takeIf { envelope.acceptedLiveEnd },
            liveFreshnessMs = Notify.glucosetimeout, validator = verified,
        )
        // Re-open the durable store; duplicates ACK successfully but cannot
        // create a fresh receipt, and an I/O failure cannot pretend to commit.
        val read = history.read(serial, source, digest, batch.samples.first().timestampMs,
            batch.samples.last().timestampMs, now, validator = verified).associateBy { it.timestampMs }
        if (!batch.samples.all { read[it.timestampMs] == it }) return false
        if (CloneSensorRegistry.qualifiedSourceIdentity(serial) != source ||
            !QualifiedSourceStock.sameProfile(digest, mobileProfile(serial, batch.sensorId)?.let(QualifiedSourceStock::profileIdentity))
        ) return false
        if (commit.liveAccepted == terminal.timestampMs &&
            WearLiveTimeWindow.isFresh(terminal.timestampMs, now, Notify.glucosetimeout)
        ) {
            acceptedReceipts.note(serial, source, terminal.timestampMs)
            runCatching {
                Applic.scheduler.execute { runCatching { dispatchAccepted(serial, source, digest, terminal) } }
            }
        }
        UiRefreshBus.requestSyncedDataRefresh()
        return true
    }

    fun history(
        serial: String, fromMs: Long, throughMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): List<QualifiedSourceStock.Sample> {
        if (!QualifiedSourceStock.ENABLED || Applic.isWearable || SensorOwnershipRuntime.readsLocally(serial) ||
            CurrentDisplaySource.resolveViewModeForSensor(serial) in listOf(1, 3)
        ) return emptyList()
        val key = SensorIdentity.resolveRoomStorageSensorId(serial) ?: return emptyList()
        val source = CloneSensorRegistry.qualifiedSourceIdentity(key) ?: return emptyList()
        val profile = mobileProfile(key) ?: return emptyList()
        val digest = QualifiedSourceStock.profileIdentity(profile) ?: return emptyList()
        return store()?.read(key, source, digest, fromMs, throughMs, nowMs, validator = validator(key, profile, digest)).orEmpty()
    }
}
