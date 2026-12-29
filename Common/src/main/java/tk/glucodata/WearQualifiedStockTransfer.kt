package tk.glucodata

import java.io.File

/**
 * A typed zero-triple envelope on the existing authenticated Wear history path.
 * Older sync2 parsers see no glucose rows, even if a stale capability cache
 * survives an upgrade/downgrade. The ordinary v1 stock gate is unchanged.
 */
internal object WearQualifiedStockTransfer {
    private const val VERSION = 1
    private const val FLAG_QUALIFIED = 32
    private const val FLAG_LIVE = 16
    private const val HEADER = 5

    data class Envelope(val batch: QualifiedSourceStock.Batch, val acceptedLiveEnd: Boolean)

    fun encode(batch: QualifiedSourceStock.Batch, acceptedLiveEnd: Boolean): ByteArray? =
        QualifiedSourceStock.encode(batch)?.let {
            byteArrayOf(VERSION.toByte(), (FLAG_QUALIFIED or if (acceptedLiveEnd) FLAG_LIVE else 0).toByte(), 0, 0, 0) + it
        }

    fun isEnvelope(bytes: ByteArray?): Boolean =
        bytes != null && bytes.size > HEADER && bytes[0].toInt() == VERSION &&
            (bytes[1].toInt() and FLAG_QUALIFIED) != 0

    fun decode(bytes: ByteArray?): Envelope? {
        if (!isEnvelope(bytes) || bytes == null) return null
        val flags = bytes[1].toInt()
        if (flags != FLAG_QUALIFIED && flags != (FLAG_QUALIFIED or FLAG_LIVE) ||
            bytes[2] != 0.toByte() || bytes[3] != 0.toByte() || bytes[4] != 0.toByte()
        ) return null
        val batch = QualifiedSourceStock.decode(bytes.copyOfRange(HEADER, bytes.size)) ?: return null
        return Envelope(batch, flags and FLAG_LIVE != 0)
    }

    private val acceptedReceipts = WearCloneRelayReceipts()

    private fun key(serial: String): String =
        (SensorIdentity.canonicalSensorId(serial) ?: serial).lowercase(java.util.Locale.ROOT)

    private fun lastAccepted(serial: String, nowMs: Long): Long? {
        if (!QualifiedSourceStock.ENABLED || SensorOwnershipRuntime.readsLocally(serial)) return null
        val node = HistorySyncAccess.wearCloneCompanion() ?: return null
        val receipt = acceptedReceipts.sample(key(serial), node) ?: return null
        // Check exact durable row again: profile/source may have changed.
        return receipt.takeIf { history(serial, it, it, nowMs).singleOrNull() != null }
    }

    fun acceptedTerminal(serial: String, nowMs: Long = System.currentTimeMillis()): Long? =
        lastAccepted(serial, nowMs)?.takeIf { WearLiveTimeWindow.isFresh(it, nowMs, Notify.glucosetimeout) }

    /** Loss timing, not an acquisition proof. Remain tied to the exact primary
     * source and the actual last accepted event even after its freshness window.
     */
    @JvmStatic
    fun primaryLossTime(): Long = runCatching {
        if (!QualifiedSourceStock.ENABLED || !Applic.isWearable) return@runCatching 0L
        val serial = SensorIdentity.resolveMainSensor() ?: return@runCatching 0L
        lastAccepted(serial, System.currentTimeMillis()) ?: 0L
    }.getOrDefault(0L)

    fun clearReceipt(serial: String) = acceptedReceipts.clear(key(serial))

    private fun store(): QualifiedSourceStockHistory? =
        Applic.app?.filesDir?.let { QualifiedSourceStockHistory(File(it, "qualified-source-history")) }

    private fun validator(
        profile: WearCalibrationPayload,
        profileId: ByteArray,
    ): (QualifiedSourceStock.Sample) -> Boolean = { row ->
        QualifiedSourceStock.matchesResolved(
            row, profileId, QualifiedSourceStock.profileIdentity(profile),
            SyncedWearCalibrationProvider.calibrateWithPayload(
                row.stockMgdl, row.timestampMs, false, 1f, profile,
            ),
        )
    }

    /** New peer only. The profile accompanies the ordinary CAL exchange; no
     * stock or display substitute is put in v1 triples. */
    fun sendFromPhone(serial: String, fromSec: Long, liveTail: Boolean): Long? {
        if (!QualifiedSourceStock.ENABLED || Applic.isWearable || CloneSensorRegistry.isCloneSensor(serial) ||
            !SensorOwnershipRuntime.readsLocally(serial) || !CalibrationAccess.isCalibrationStateLoaded()
        ) return null
        val peers = MessageSender.ownershipTargets().filter {
            WearProtocol.supportsQualifiedStock(it)
        }
        if (peers.isEmpty()) return null
        val revision = CalibrationAccess.getRevision()
        val exported = CalibrationProfileAccess.exportWearCloneProfileForSensorAsJson(serial) ?: return null
        val profile = WearSync2.calibrationPayload(serial, 0).copy(mirrorProfileJson = exported)
        val digest = QualifiedSourceStock.profileIdentity(profile) ?: return null
        if (CalibrationAccess.getRevision() != revision) return null
        val storageId = SensorIdentity.resolveRoomStorageSensorId(serial) ?: return null
        val now = System.currentTimeMillis()
        val fromMs = fromSec * 1000L
        val source = NotificationHistorySource.getRawHistory(fromMs, serial)
        val native = Natives.getGlucoseHistoryForSensor(serial, (fromSec - 1L).coerceAtLeast(0L))
        val scale = if (Applic.unit == 1) 18.0182f else 1f
        val rows = QualifiedSourceStockProducer.select(
            source, native, storageId, fromMs, WearLiveTimeWindow.latestAllowedMs(now), profile,
        ) { stock, stamp -> CalibrationAccess.resolveStockForUpload(stock / scale, stamp, serial) * scale }
        if (rows.isEmpty() || CalibrationAccess.getRevision() != revision) return null
        // The enclosing ordinary serve carries the actual CAL wire revision.
        // If that profile is not committed yet, the receiver refuses this
        // batch; a subsequent tail or sync can re-serve it safely.
        val last = rows.last()
        for (peer in peers) {
            for (chunk in rows.chunked(360)) {
                if (CalibrationAccess.getRevision() != revision ||
                    !SensorOwnershipRuntime.readsLocally(serial) ||
                    !WearProtocol.supportsQualifiedStock(peer)
                ) return null
                val acceptedEnd = liveTail && chunk.last() == last &&
                    WearLiveTimeWindow.isFresh(last.timestampMs, System.currentTimeMillis(), Notify.glucosetimeout) &&
                    SensorOwnershipRuntime.hasRecentExactLocalReading(serial, last.timestampMs, Notify.glucosetimeout)
                val bytes = encode(QualifiedSourceStock.Batch(serial, digest, chunk), acceptedEnd) ?: return null
                if (!MessageSender.sendQualifiedStockAwait(peer, bytes)) return null
            }
        }
        return last.timestampMs
    }

    /** Called only on the ordinary sync executor, and only from the actual
     * authenticated node that delivered this envelope.
     */
    fun accept(
        bytes: ByteArray?,
        node: String?,
        nowMs: Long = System.currentTimeMillis(),
    ): QualifiedSourceStockHistory.Commit? {
        if (!QualifiedSourceStock.ENABLED || !Applic.isWearable || node == null || node != HistorySyncAccess.wearCloneCompanion() ||
            !WearProtocol.supportsQualifiedStock(node)
        ) return null
        val envelope = decode(bytes) ?: return null
        val wire = envelope.batch
        val serial = SensorIdentity.canonicalSensorId(wire.sensorId) ?: wire.sensorId
        if (!SensorIdentity.isUsableSensorId(serial) || CloneSensorRegistry.isCloneSensor(serial) ||
            SensorOwnershipRuntime.readsLocally(serial)
        ) return null
        val profile = SyncedWearCalibrationProvider.verifiedQualifiedProfile(serial, node) ?: return null
        val digest = QualifiedSourceStock.profileIdentity(profile) ?: return null
        if (!QualifiedSourceStock.sameProfile(wire.profile, digest)) return null
        val terminal = wire.samples.last()
        val historyStore = store() ?: return null
        val verified = validator(profile, digest)
        if (!wire.samples.all(verified)) return null
        val result = historyStore.commit(
            QualifiedSourceStock.Batch(serial, digest, wire.samples), node, nowMs,
            requalifySameStock = true,
            liveEndMs = terminal.timestampMs.takeIf { envelope.acceptedLiveEnd },
            liveFreshnessMs = Notify.glucosetimeout,
            validator = verified,
        )
        // A successful Data Layer transport is not an applied sample. ACK only
        // after reopening the exact durable source/profile/stamp(s); a duplicate
        // may ACK but cannot consume another live disposition.
        val persisted = historyStore.read(
            serial, node, digest, wire.samples.first().timestampMs, terminal.timestampMs, nowMs,
            validator = verified,
        ).associateBy { it.timestampMs }
        if (!wire.samples.all { persisted[it.timestampMs] == it } ||
            node != HistorySyncAccess.wearCloneCompanion() ||
            !QualifiedSourceStock.sameProfile(digest,
                SyncedWearCalibrationProvider.verifiedQualifiedProfile(serial, node)?.let(QualifiedSourceStock::profileIdentity))
        ) return null
        if (result.liveAccepted == terminal.timestampMs &&
            WearLiveTimeWindow.isFresh(terminal.timestampMs, nowMs, Notify.glucosetimeout) &&
            node == HistorySyncAccess.wearCloneCompanion() && !SensorOwnershipRuntime.readsLocally(serial) &&
            history(serial, terminal.timestampMs, terminal.timestampMs, nowMs).singleOrNull() == terminal
        ) {
            acceptedReceipts.note(key(serial), node, terminal.timestampMs)
            if (SensorIdentity.matches(SensorIdentity.resolveMainSensor(), serial) &&
                terminal.timestampMs > maxOf(SuperGattCallback.lastfoundL, Natives.lastglucosetime())
            ) {
                // A verified, newly committed peer event can clear loss; it is
                // still not a local BLE sample. High/low alerts use the normal
                // existing mirrored alert events from the collecting phone.
                Notify.clearSignalLoss()
                SuperGlucoseAlarms.rescheduleLossAlarmFromLastReading(true)
            }
            HistorySyncAccess.wakeWearCloneSourcesAfterReceipt()
        }
        // Never mint an ordinary native/local-source receipt from this store.
        return result
    }

    /** Revalidate every read. A new/absent profile or different selected phone
     * cannot make a retained source row visible as uncalibrated glucose.
     */
    fun history(
        serial: String,
        fromMs: Long,
        throughMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ): List<QualifiedSourceStock.Sample> {
        if (!QualifiedSourceStock.ENABLED || !Applic.isWearable || CloneSensorRegistry.isCloneSensor(serial)) return emptyList()
        val key = SensorIdentity.canonicalSensorId(serial) ?: serial
        val node = HistorySyncAccess.wearCloneCompanion() ?: return emptyList()
        val profile = SyncedWearCalibrationProvider.verifiedQualifiedProfile(key, node) ?: return emptyList()
        val digest = QualifiedSourceStock.profileIdentity(profile) ?: return emptyList()
        return store()?.read(key, node, digest, fromMs, throughMs, nowMs, validator = validator(profile, digest)).orEmpty()
    }
}
