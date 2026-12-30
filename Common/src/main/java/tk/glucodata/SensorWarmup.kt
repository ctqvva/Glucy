package tk.glucodata

import android.content.Context
import android.content.SharedPreferences
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import tk.glucodata.drivers.ManagedSensorRuntime
import tk.glucodata.ui.GlucosePoint
import tk.glucodata.warmup.*

/** Durable exclusions are separate from glucose storage. All readers use the same half-open
 * window, including retries. Only live samples advance the adaptive decision. */
object SensorWarmup {
    private val lock = Any()
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    @Volatile private var windows = emptyMap<String, List<WarmupWindow>>()
    private val samples = mutableMapOf<String, MutableList<GlucosePoint>>()
    private lateinit var storage: SharedPreferences
    private lateinit var preferences: WarmupPreferences
    private val pending = mutableMapOf<String, Pending>()
    private val waiting = mutableMapOf<Pair<String, WarmupOutput>, Deferred>()
    private data class Deferred(val time: Long, val send: () -> Unit)
    private data class Pending(val time: Long, val lanes: LiveReadingLanes, val rate: Float, val gen: Int, val unit: Int)

    @JvmStatic fun initialize(context: Context) {
        preferences = WarmupPreferences(context)
        storage = context.getSharedPreferences("sensor_warmup_history", Context.MODE_PRIVATE)
        val restored = storage.all.values.mapNotNull { raw -> runCatching { decode(raw as String) }.getOrNull() }
        synchronized(lock) {
            windows = emptyMap()
            samples.clear()
            pending.clear()
            waiting.clear()
            restored.forEach(::index)
            restored.filterNot { it.finished }.forEach(::schedule)
        }
        settingsChanged(preferences.read())
    }

    internal fun encode(w: WarmupWindow): String = JSONArray().apply {
        put(w.session.serial)
        put(w.session.startMs)
        put(w.session.vendorDurationMs)
        put(w.mode.name)
        put(w.until)
        put(w.finished)
        put(w.last)
        put(JSONArray(w.session.aliases))
        put(JSONArray(w.delayed.flatMap { listOf(it.first, it.until, it.mask.toLong()) }))
        put(w.awaitingOwner)
        put(w.skipRequested)
    }.toString()

    internal fun decode(raw: String): WarmupWindow = JSONArray(raw).let { a ->
        val aliases = a.getJSONArray(7)
        val session = WarmupSession(a.getString(0), a.getLong(1), a.getLong(2),
            (0 until aliases.length()).map { aliases.getString(it) }.toSet())
        val spans = a.getJSONArray(8)
        val ranges = (0 until spans.length() step 3).map {
            OutputHold(spans.getLong(it), spans.getLong(it + 1), spans.getInt(it + 2))
        }
        require(ranges.zipWithNext().all { (a, b) -> a.until == b.first })
        require(a.getBoolean(5) || ranges.lastOrNull()?.until == a.getLong(4))
        WarmupWindow(session, WarmupMode.valueOf(a.getString(3)), a.getLong(4), ranges,
            a.getBoolean(5), a.getLong(6), a.optBoolean(9), a.optBoolean(10))
    }

    private val WarmupSession.key get() = "${startMs / 1000}/$serial"
    private fun index(w: WarmupWindow) {
        val updated = windows.toMutableMap()
        for (alias in w.session.aliases) {
            val key = alias.uppercase()
            updated[key] = updated[key].orEmpty().filterNot { it.session.key == w.session.key } + w
        }
        windows = updated
    }

    private fun save(w: WarmupWindow, invalidate: Boolean = true) {
        index(w)
        storage.edit().putString(w.session.key, encode(w)).apply()
        if (invalidate) changes.value++
        if (w.finished) {
            for (output in WarmupOutput.entries) {
                val row = waiting.remove(w.session.key to output) ?: continue
                if (row.time / 1000 == w.last / 1000 && !output.inMask(w.delayedMask(row.time))) {
                    Applic.scheduler.execute {
                        runCatching(row.send).onFailure { Log.stack("SensorWarmup", "release $output", it) }
                    }
                }
            }
        }
    }

    private fun records(id: String?) = if (id == null || windows.isEmpty()) emptyList()
        else windows[id] ?: windows[id.uppercase()].orEmpty()
    internal fun window(session: WarmupSession) = records(session.serial).find { it.session.key == session.key }

    internal fun pendingMirrorSession(id: String, startMs: Long) = records(id).firstOrNull {
        it.awaitingOwner && !it.finished && it.start == startMs / 1000 * 1000
    }?.session

    @JvmStatic @JvmOverloads fun hidden(id: String?, time: Long, exchange: Boolean = false): Boolean =
        records(id).any { it.hides(time, exchange) }

    @JvmStatic fun delayedMask(id: String?, time: Long) =
        records(id).fold(0) { mask, w -> mask or w.delayedMask(time) }

    fun hidden(id: String?, time: Long, output: WarmupOutput) = output.inMask(delayedMask(id, time))

    /** Share a resolved value only across destinations with identical excluded history. */
    @JvmStatic fun outputGroups(id: String?, allowed: Int, timeMs: Long): IntArray {
        // With no live cache the exchange resolver searches twice its longest history window.
        val from = timeMs - 2 * CurrentDisplaySource.liveHistoryWindowMs(DisplayTrendSource.TREND_WINDOW_MS, causal = true)
        val groups = mutableListOf(allowed)
        for (window in records(id)) {
            if (window.until <= from) continue
            for (hold in window.delayed) {
                if (hold.until <= from) continue
                for (i in groups.indices) {
                    val held = groups[i] and hold.mask
                    if (held == 0 || held == groups[i]) continue
                    groups[i] = groups[i] xor held
                    groups.add(held)
                }
            }
        }
        return groups.toIntArray()
    }

    /** These destinations consume the original record before live dispatch. Keep at most
     * its newest candidate until the decision, without blocking acquisition or replaying a batch. */
    internal fun whenShareable(id: String, time: Long, output: WarmupOutput, send: () -> Unit) {
        synchronized(lock) {
            val window = records(id).firstOrNull { output.inMask(it.delayedMask(time)) }
            if (window != null) {
                val key = window.session.key to output
                if (!window.finished && time > (waiting[key]?.time ?: 0L)) waiting[key] = Deferred(time, send)
                return
            }
        }
        send()
    }

    /** Called outside driver locks. Ignore expired clocks, followers and unknown sources. */
    internal fun register(session: WarmupSession, now: Long = System.currentTimeMillis()): WarmupWindow? {
        if (!::preferences.isInitialized) return null
        window(session)?.let { return it }
        if (!session.activeAt(WarmupMode.FULL, now) && !session.activeAt(WarmupMode.VENDOR, now)) return null
        return synchronized(lock) {
            val settings = preferences.read()
            window(session) ?: WarmupWindow.begin(session, settings).let {
                // First contact after this mode's deadline is a permanent pass for
                // this activation, even if a longer mode is selected later.
                val initial = if (settings.enabled && session.activeAt(settings.mode, now)) it else it.finish(it.start)
                save(initial)
                if (!initial.finished) schedule(initial)
                initial
            }
        }
    }

    private fun discover(id: String, startHint: Long, now: Long): WarmupWindow? {
        if (!::preferences.isInitialized || startHint > 0 && now - startHint >= 255 * MINUTE_MS) return null
        val known = records(id).lastOrNull { now - it.session.startMs in 0 until 255 * MINUTE_MS }
        if (known != null && (startHint <= 0 || startHint / 1000 == known.start / 1000)) return known
        if (CloneSensorRegistry.isCloneSensor(id)) return null
        val native = runCatching { Natives.getSensorUiSnapshot(id) }.getOrNull()
        val nativeStart = native?.getOrNull(2) ?: startHint
        if (nativeStart > 0 && now - nativeStart >= 255 * MINUTE_MS) return null
        val managed = ManagedSensorRuntime.resolveUiSnapshot(id, id)
        // A managed history shell looks like Libre 2 by elimination, even for cloud followers.
        if (managed == null && (native?.getOrNull(5) ?: 0L) != 0L) return null
        val vendor = SensorVendor.fromNativeKind(native?.firstOrNull()?.toInt() ?: -1)
        return warmupSession(id, managed, nativeStart, vendor, now)?.let { register(it, now) }
    }

    /** Carry the decision with raw Wear history, including after a reconnect. Never use a
     * mirror shell's first stored sample as a new insertion clock. */
    internal fun peerWindow(id: String): ByteArray? {
        val w = records(id).maxByOrNull { it.start } ?: return null
        return encode(w.copy(session = w.session.copy(aliases = setOf(w.session.serial)))).toByteArray()
    }

    internal fun receiveWindow(id: String, data: ByteArray, localOwner: Boolean) {
        if (!::preferences.isInitialized) return
        val w = runCatching { decode(data.decodeToString()) }.getOrNull() ?: return
        val now = System.currentTimeMillis()
        if (!SensorIdentity.matches(w.session.serial, id) || w.start !in 1..now ||
            w.session.vendorDurationMs !in MINUTE_MS..255 * MINUTE_MS ||
            w.until !in w.start..(w.session.startMs + w.session.durationMs(w.mode)) ||
            w.delayed.any { it.first < w.start || it.until > w.until || it.first >= it.until } ||
            (w.last != 0L && w.last !in w.start..now)) return
        // Never import aliases. A mirror must defer to the owner's final boundary even
        // after restart or a local Skip request while the owner was disconnected.
        val session = w.session.copy(serial = id, aliases = setOf(id) + SensorIdentity.resolveRoomQuerySensorIds(id))
        if (localOwner) {
            // Older peers marked their own Skip finished before requesting it.
            if (!w.awaitingOwner || (!w.skipRequested && !w.finished)) return
            val current = window(session) ?: return
            // A retry can arrive after the owner has already released its latest sample.
            if (current.finished) WearSync2.pushWarmupDecision(id) else skip(current.session)
            return
        }
        if (w.awaitingOwner || w.skipRequested) return
        val released = synchronized(lock) {
            val existing = window(session)
            if (existing?.finished == true && (!existing.awaitingOwner || !w.finished)) return
            if (!w.finished && existing != null && existing.last > w.last) return
            val next = w.copy(session = existing?.session ?: session, awaitingOwner = !w.finished,
                skipRequested = !w.finished && existing?.skipRequested == true)
            // Retry on contact, including an unchanged owner window after reconnect.
            if (next.skipRequested) WearSync2.pushWarmupDecision(id)
            if (existing == next) return
            save(next, invalidate = existing == null || next.finished || existing.until != next.until)
            if (next.finished) {
                pending.remove(session.key)
                samples.remove(session.key)
            }
            // The owner can finish with a metadata-only chunk. A newer tail will be
            // dispatched after Room commits it, but a tail already here needs release.
            if (next.finished && existing != null && existing.last / 1000 == next.last / 1000 &&
                now - existing.last in 0..Notify.glucosetimeout && !next.hides(existing.last)
            ) existing.delayedMask(existing.last) else 0
        }
        if (!Applic.isWearable && released != 0) {
            WearSync2.resumeSyncedReading(id, w.last / 1000 * 1000, released)
            NightscoutUploadWake.afterLiveNativeWrite("warmup-peer", w.last)
        }
    }

    /** A null reply parks just this sensor's destination cursor. Advancing it while the
     * boundary can move would lose the fresh reading released by Skip or timeout. */
    @JvmStatic fun exchangeWindows(id: String, startMs: Long, output: WarmupOutput? = WarmupOutput.NIGHTSCOUT): LongArray? {
        val now = System.currentTimeMillis()
        if (startMs > 0 && now - startMs in 0 until 255 * MINUTE_MS) {
            runCatching { discover(id, startMs, now) }.onFailure { Log.stack("SensorWarmup", "export lookup", it) }
        }
        val rows = records(id)
        if (output != null && rows.any { it.delaying(output) }) return null
        val bit = output?.bit ?: WarmupOutput.LOCAL
        return rows.flatMap { it.delayed }.filter { it.mask and bit != 0 }
            .flatMap { listOf(it.first / 1000, (it.until + 999) / 1000) }.toLongArray()
    }

    @JvmStatic fun prepare(id: String?, sampleMs: Long) {
        if (id.isNullOrBlank() || System.currentTimeMillis() - sampleMs !in 0..Notify.glucosetimeout) return
        runCatching { discover(id, 0L, System.currentTimeMillis()) }
            .onFailure { Log.stack("SensorWarmup", "prepare", it) }
    }

    @JvmStatic @JvmOverloads fun onReading(id: String?, startHint: Long, time: Long, lanes: LiveReadingLanes,
                             rate: Float, gen: Int, fromPeer: Boolean = false) {
        if (id.isNullOrBlank()) return
        val now = System.currentTimeMillis()
        if (now - time !in 0..Notify.glucosetimeout) return
        val session = runCatching { discover(id, startHint, now)?.session }
            .onFailure { Log.stack("SensorWarmup", "session lookup", it) }.getOrNull() ?: return
        synchronized(lock) {
            val w = window(session) ?: return
            if (w.finished || time < w.start || time <= w.last) return
            if (fromPeer && w.awaitingOwner) {
                save(w.copy(last = time), invalidate = false)
                return
            }
            val series = samples.getOrPut(session.key) { mutableListOf() }
            // Never mix calibrated or already smoothed values into the insertion noise estimate.
            val mgdl = if (lanes.isResolved) lanes.stockEvidenceMgdl
                else lanes.stockAuto * if (Applic.unit == 1) Applic.mgdLmult else 1f
            if (GlucoseValuePlausibility.isPlausibleMgdl(mgdl)) {
                series.add(GlucosePoint(mgdl, "", time, sensorSerial = session.serial))
            } else {
                series.clear()
            }
            if (series.size > 5) series.removeAt(0)
            val next = w.copy(last = time, awaitingOwner = false)
            if (w.skipRequested || time >= w.until || now >= w.until || session.settled(w.mode, series, time)) {
                pending.remove(session.key)
                samples.remove(session.key)
                save(next.finish(now))
            } else {
                pending[session.key] = Pending(time, lanes, rate, gen, Applic.unit)
                save(next, invalidate = false)
                if (w.awaitingOwner) schedule(next) // Local acquisition resumed after a handoff.
            }
        }
    }

    private fun schedule(w: WarmupWindow) {
        if (w.awaitingOwner) return
        val delay = (w.until - System.currentTimeMillis()).coerceAtLeast(0)
        Applic.scheduler.schedule(checkDeadline@{
            synchronized(lock) {
                val current = window(w.session) ?: return@checkDeadline
                if (!current.finished && !current.awaitingOwner && current.until == w.until) {
                    if (System.currentTimeMillis() < w.until) schedule(w) else skip(w.session)
                }
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    internal fun settingsChanged(settings: WarmupSettings) {
        val active = windows.values.flatten().filterNot { it.finished }.distinctBy { it.session.key }
        active.forEach { w ->
            synchronized(lock) {
                val current = window(w.session) ?: return@forEach
                if (current.finished || (current.awaitingOwner && settings.enabled)) return@forEach
                val changed = current.change(settings, System.currentTimeMillis())
                if (changed.finished) skip(current.session)
                else if (changed != current) {
                    save(changed)
                    if (changed.until != current.until) schedule(changed)
                }
            }
        }
    }

    internal fun skip(session: WarmupSession) {
        val now = System.currentTimeMillis()
        val (last, sendOutputs) = synchronized(lock) {
            val w = window(session) ?: return
            if (w.finished) return
            if (w.awaitingOwner) {
                // A mirror's last sample may be older than the owner's. Keep every
                // hold in place until the owner's reply, even across a restart.
                if (!w.skipRequested) {
                    save(w.copy(skipRequested = true))
                    WearSync2.pushWarmupDecision(session.serial)
                }
                return
            }
            save(w.finish(now))
            samples.remove(session.key)
            val local = if (w.hides(w.last)) WarmupOutput.LOCAL else 0
            pending.remove(session.key) to (w.delayedMask(w.last) or local)
        }
        Applic.scheduler.execute {
            UiRefreshBus.requestImmediateDataRefresh()
            val id = session.serial
            WearSync2.pushWarmupDecision(id)
            val time = window(session)?.last ?: return@execute
            if (time <= 0 || System.currentTimeMillis() - time !in 0..Notify.glucosetimeout ||
                !SensorIdentity.matches(SensorIdentity.resolveMainSensor(), id) || hidden(id, time)
            ) return@execute
            if (!SensorOwnershipRuntime.readsLocally(id)) {
                if (!Applic.isWearable && sendOutputs and WarmupOutput.ALL != 0) {
                    WearSync2.resumeSyncedReading(id, time, sendOutputs and WarmupOutput.ALL)
                    NightscoutUploadWake.afterLiveNativeWrite("warmup-peer", time)
                }
                return@execute
            }
            val outputs = sendOutputs and WarmupOutput.ALL
            val local = sendOutputs and WarmupOutput.LOCAL != 0
            val pendingSample = last?.takeIf { it.time == time && it.unit == Applic.unit }
            if (local && pendingSample != null) {
                SuperGattCallback.processExternalCurrentReading(id, pendingSample.lanes, pendingSample.rate,
                    time, pendingSample.gen, session.startMs, outputs)
            } else {
                if (sendOutputs == 0) return@execute
                val fresh = CurrentGlucoseSource.getFresh(Notify.glucosetimeout, id) ?: return@execute
                if (fresh.timeMillis / 1000 != time / 1000 || !SensorIdentity.matches(fresh.sensorId, id)) return@execute
                if (!local) {
                    // In exchange-only mode the local callback already handled alerts and speech.
                    SuperGattCallback.emitExchangeOutputs(id, fresh.numericValue, fresh.rate, 0, fresh.timeMillis,
                        session.startMs, fresh.timeMillis / 1000L, fresh.sensorGen, fresh.valueText, false, fresh, outputs)
                } else {
                    val lanes = if (fresh.calibratedNumericValue.isFinite() && fresh.calibratedNumericValue > 0f)
                        LiveReadingLanes.resolved(fresh.calibratedNumericValue)
                    else LiveReadingLanes.stock(fresh.numericValue, fresh.rawNumericValue)
                    SuperGattCallback.processExternalCurrentReading(id, lanes, fresh.rate, fresh.timeMillis,
                        fresh.sensorGen, session.startMs, outputs)
                }
            }
            NightscoutUploadWake.afterLiveNativeWrite("warmup", time)
        }
    }
}
