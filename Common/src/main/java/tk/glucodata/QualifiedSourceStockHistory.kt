package tk.glucodata

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Durable source readings, intentionally separate from untagged native triples.
 *
 * The caller must attest the selected companion/Clone binding and obtain the
 * current clinical profile before calling either operation. Every read also
 * recomputes the sample's calibration through the caller's validated profile.
 * The file contains measurements, not live receipts; restarting never renews
 * a reading's freshness. Sensor/source identity and profile are exact, not
 * inferred from timestamps or display names.
 */
internal class QualifiedSourceStockHistory(private val directory: File) {

    data class Commit(val newlyWritten: Set<Long> = emptySet(), val liveAccepted: Long? = null)

    private data class Key(val source: String, val timestampMs: Long)
    private data class Row(
        val key: Key,
        val profile: ByteArray,
        val sample: QualifiedSourceStock.Sample,
        val acceptedLive: Boolean,
    )

    fun commit(
        batch: QualifiedSourceStock.Batch,
        sourceId: String,
        nowMs: Long,
        requalifySameStock: Boolean = false,
        liveEndMs: Long? = null,
        liveFreshnessMs: Long = 0L,
        validator: (QualifiedSourceStock.Sample) -> Boolean,
    ): Commit = synchronized(diskLock) {
        if (!validIdentity(sourceId) || nowMs <= 0 ||
            QualifiedSourceStock.encode(batch) == null
        ) return@synchronized Commit()

        // Snapshot externally supplied arrays so a caller cannot mutate the
        // persisted attestation after validation.
        val profile = batch.profile.copyOf()
        val path = fileFor(batch.sensorId)
        val earliest = (nowMs - RETENTION_MS).coerceAtLeast(1)
        val latest = WearLiveTimeWindow.latestAllowedMs(nowMs)
        val rows = load(path, batch.sensorId) ?: return@synchronized Commit()
        val oldSize = rows.size
        rows.entries.removeAll { it.key.timestampMs < earliest }
        var changed = rows.size != oldSize
        val added = mutableSetOf<Long>()
        var newlyLive: Long? = null
        val liveEnd = liveEndMs?.takeIf {
            it == batch.samples.last().timestampMs && liveFreshnessMs > 0L &&
                WearLiveTimeWindow.isFresh(it, nowMs, liveFreshnessMs)
        }
        val acceptedTimes = rows.values.filter { it.acceptedLive }.mapTo(HashSet()) { it.sample.timestampMs }
        val firstMeasuredByTime = rows.values.groupBy { it.sample.timestampMs }
            .mapValues { (_, entries) -> entries.map { it.sample.stockMgdl10 }.toMutableSet() }.toMutableMap()
        for (sample in batch.samples) {
            if (sample.timestampMs !in earliest..latest || !valid(sample) || !validator(sample)) continue
            val key = Key(sourceId, sample.timestampMs)
            val previous = rows[key]
            if (previous == null) {
                val known = firstMeasuredByTime[sample.timestampMs]
                if (known != null && known.any { it != sample.stockMgdl10 }) continue
                rows[key] = Row(key, profile, sample, false)
                // A re-pair or transport change may give the same physical
                // reading a new source binding, but not a second live receipt.
                if (known == null) {
                    firstMeasuredByTime[sample.timestampMs] = mutableSetOf(sample.stockMgdl10)
                    added += sample.timestampMs
                }
                changed = true
            } else if (requalifySameStock && previous.sample.stockMgdl10 == sample.stockMgdl10 &&
                !QualifiedSourceStock.sameProfile(previous.profile, profile)
            ) {
                // A revised profile can requalify the original measurement.
                // This is not a new reading and must not renew a live proof.
                rows[key] = Row(key, profile, sample, previous.acceptedLive)
                changed = true
            }
            // History may arrive before the first genuine marked current
            // event. The marker is independent of row insertion, durable, and
            // consumed exactly once per measurement across peer/profile changes.
            val committed = rows[key]
            if (sample.timestampMs == liveEnd && sample.timestampMs !in acceptedTimes &&
                committed?.sample == sample && QualifiedSourceStock.sameProfile(committed.profile, profile)
            ) {
                rows[key] = committed.copy(acceptedLive = true)
                acceptedTimes += sample.timestampMs
                newlyLive = sample.timestampMs
                changed = true
            }
        }
        if (rows.size > MAX_ROWS) {
            val remove = rows.keys.sortedWith(compareBy<Key> { it.timestampMs }.thenBy { it.source })
                .take(rows.size - MAX_ROWS)
            for (key in remove) {
                rows.remove(key)
                if (key.source == sourceId) {
                    added.remove(key.timestampMs)
                    if (newlyLive == key.timestampMs) newlyLive = null
                }
            }
            changed = true
        }
        if (!changed || !persist(path, batch.sensorId, rows.values)) return@synchronized Commit()
        Commit(added.toSet(), newlyLive)
    }

    fun read(
        sensorId: String,
        sourceId: String,
        profile: ByteArray,
        startMs: Long,
        endMs: Long,
        nowMs: Long = System.currentTimeMillis(),
        liveOnly: Boolean = false,
        validator: (QualifiedSourceStock.Sample) -> Boolean,
    ): List<QualifiedSourceStock.Sample> = synchronized(diskLock) {
        if (!SensorIdentity.isUsableSensorId(sensorId) || !validIdentity(sourceId) ||
            profile.size != PROFILE_BYTES || endMs < startMs || nowMs <= 0
        ) return@synchronized emptyList()
        val rows = load(fileFor(sensorId), sensorId) ?: return@synchronized emptyList()
        val first = maxOf(startMs, nowMs - RETENTION_MS, 1L)
        val last = minOf(endMs, WearLiveTimeWindow.latestAllowedMs(nowMs))
        rows.values.asSequence().filter {
            it.key.source == sourceId && it.key.timestampMs in first..last &&
                QualifiedSourceStock.sameProfile(it.profile, profile) && (!liveOnly || it.acceptedLive) && validator(it.sample)
        }.map { it.sample }.sortedBy { it.timestampMs }.toList()
    }

    private fun fileFor(sensor: String): File =
        File(directory, MessageDigest.getInstance("SHA-256").digest(sensor.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xff) } + ".qss")

    private fun load(path: File, sensor: String): MutableMap<Key, Row>? {
        if (!path.exists()) return mutableMapOf()
        if (!path.isFile || path.length() > MAX_FILE_BYTES) return null
        return runCatching {
            DataInputStream(BufferedInputStream(path.inputStream())).use { input ->
                require(input.readInt() == MAGIC && input.readUTF() == sensor)
                val count = input.readInt()
                require(count in 0..MAX_ROWS)
                val rows = HashMap<Key, Row>(count)
                repeat(count) {
                    val source = input.readUTF()
                    require(validIdentity(source))
                    val profile = ByteArray(PROFILE_BYTES).also(input::readFully)
                    val sample = QualifiedSourceStock.Sample(input.readLong(), input.readInt(), input.readInt())
                    require(valid(sample))
                    val key = Key(source, sample.timestampMs)
                    val live = input.readBoolean()
                    require(rows.put(key, Row(key, profile, sample, live)) == null)
                }
                require(input.read() == -1)
                rows
            }
        }.getOrNull()
    }

    private fun persist(path: File, sensor: String, rows: Collection<Row>): Boolean {
        var temporary: File? = null
        return try {
            if (!directory.exists() && !directory.mkdirs()) return false
            val target = File.createTempFile("qualified-", ".tmp", directory).also { temporary = it }
            FileOutputStream(target).use { stream ->
                DataOutputStream(BufferedOutputStream(stream)).use { output ->
                    output.writeInt(MAGIC)
                    output.writeUTF(sensor)
                    output.writeInt(rows.size)
                    rows.forEach { row ->
                        output.writeUTF(row.key.source)
                        output.write(row.profile)
                        output.writeLong(row.sample.timestampMs)
                        output.writeInt(row.sample.stockMgdl10)
                        output.writeInt(row.sample.resolvedMgdl10)
                        output.writeBoolean(row.acceptedLive)
                    }
                    output.flush()
                    stream.fd.sync()
                }
            }
            // Same directory, same volume. Never delete the old file before
            // rename: a failed replacement cannot destroy accepted history.
            target.renameTo(path)
        } catch (_: Exception) {
            false
        } finally {
            temporary?.delete()
        }
    }

    private companion object {
        const val MAGIC = 0x51535332 // QSS2 (unreleased typed draft)
        const val PROFILE_BYTES = 32
        const val MAX_SOURCE_BYTES = 512
        const val MAX_ROWS = 43_200
        const val RETENTION_MS = 15L * 24L * 60L * 60L * 1000L
        const val MAX_FILE_BYTES = 256L + MAX_ROWS.toLong() * (3L * MAX_SOURCE_BYTES + 51L)
        // Serialise separate instances of this lightweight store too.
        val diskLock = Any()

        fun validIdentity(source: String): Boolean =
            source.isNotBlank() && source.length <= MAX_SOURCE_BYTES &&
                source.toByteArray(Charsets.UTF_8).size <= MAX_SOURCE_BYTES

        fun valid(sample: QualifiedSourceStock.Sample): Boolean =
            sample.timestampMs > 0 &&
                QualifiedSourceStock.stockInQualifiedBand(sample.stockMgdl) &&
                GlucoseValuePlausibility.isPlausibleMgdl(sample.resolvedMgdl)
    }
}
