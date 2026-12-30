package tk.glucodata.data.calibration

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import tk.glucodata.Applic
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.GlucoseReadingSource
import tk.glucodata.IntegratedStockBaseline
import tk.glucodata.JournalSnapshotAccess
import tk.glucodata.LiveReadingLanes
import tk.glucodata.Log
import tk.glucodata.MainActivity
import tk.glucodata.Natives
import tk.glucodata.R
import tk.glucodata.RestrictedMode
import tk.glucodata.SensorIdentity
import tk.glucodata.data.HistoryRepository
import tk.glucodata.data.calibration.CalibrationReminderPolicy.MAX_AGE
import tk.glucodata.data.calibration.CalibrationReminderPolicy.MINUTE
import tk.glucodata.data.calibration.JournalCalibrationPolicy.SensorLanes
import tk.glucodata.data.journal.JournalRepository
import tk.glucodata.ui.PendingNavigation
import tk.glucodata.ui.util.inDisplayUnit

/** A prompt only. No timer, alarm episode, meter command or calibration write. */
internal object CalibrationReminder {
    const val ROUTE = "calibration_reminder"
    private const val ID = 0x434D
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // A newer reading or a settings/journal edit supersedes any suspended query.
    private val generation = AtomicLong()
    private val lock = Mutex()
    private fun prefs(context: Context) = context.getSharedPreferences(ROUTE, Context.MODE_PRIVATE)

    fun settings(context: Context) = with(prefs(context)) {
        ReminderSettings(
            enabled = getBoolean("enabled", false),
            hours = getInt("hours", 24),
            limited = getBoolean("limited", true),
            start = getInt("start", 8 * 60),
            end = getInt("end", 20 * 60),
        )
    }

    fun save(context: Context, settings: ReminderSettings) {
        prefs(context).edit().putBoolean("enabled", settings.enabled).putInt("hours", settings.hours)
            .putBoolean("limited", settings.limited).putInt("start", settings.start)
            .putInt("end", settings.end).apply()
        invalidate()
    }

    data class Prompt(
        val sensor: String,
        val lanes: SensorLanes,
        val viewMode: Int,
        val isMmol: Boolean,
        val ticket: Long,
    )

    @Volatile private var active: Prompt? = null

    fun currentPrompt(): Prompt? = active?.takeIf {
        it.ticket == generation.get() && System.currentTimeMillis() - it.lanes.timestamp in 0 until MAX_AGE &&
            it.isMmol == (Applic.unit == 1) && SensorIdentity.matches(it.sensor, SensorIdentity.resolveMainSensor()) &&
            it.viewMode == CurrentDisplaySource.resolveViewModeForSensor(it.sensor)
    }

    fun invalidate() {
        generation.incrementAndGet()
        if (active == null) return
        scope.launch { lock.withLock { cancel(Applic.app) } }
    }

    private fun cancel(context: Context) {
        active = null
        runCatching { context.getSystemService(NotificationManager::class.java)?.cancel(ROUTE, ID) }
            .onFailure { Log.stack("CalibrationReminder", "Cannot clear reminder", it) }
    }

    // Only the accepted, primary live-reading callback gets here. Room may
    // still be writing this sample, so append the actual incoming stock lanes.
    fun onReading(context: Context, reading: LiveReadingLanes, rate: Float, time: Long, display: CurrentDisplaySource.Snapshot) {
        val ticket = generation.incrementAndGet()
        scope.launch {
            try {
                lock.withLock {
                    if (ticket != generation.get()) return@withLock
                    if (!prefs(context).getBoolean("enabled", false)) return@withLock
                    val config = settings(context)
                    val last = prefs(context).getLong("last", 0L)
                    val now = System.currentTimeMillis()
                    if (active != null && now - last !in 0 until MAX_AGE) active = null
                    if (active == null && !config.due(now, null, last)) return@withLock
                    val journal = JournalSnapshotAccess.revision
                    val revision = CalibrationManager.revision.value
                    val prompt = evaluate(config, reading, rate, time, display, now, ticket)
                    val delivery = System.currentTimeMillis()
                    if (prompt == null || ticket != generation.get() || journal != JournalSnapshotAccess.revision ||
                        revision != CalibrationManager.revision.value || delivery - time !in 0 until MAX_AGE ||
                        !config.due(delivery, null, 0) || !SensorIdentity.matches(prompt.sensor, SensorIdentity.resolveMainSensor()) ||
                        prompt.viewMode != CurrentDisplaySource.resolveViewModeForSensor(prompt.sensor) ||
                        prompt.isMmol != (Applic.unit == 1) || !RestrictedMode.current().canCalibrate
                    ) {
                        if (active != null) cancel(context)
                        return@withLock
                    }
                    if (active == null) {
                        if (!config.due(delivery, null, last) || !post(context, time + MAX_AGE - delivery)) return@withLock
                        prefs(context).edit().putLong("last", delivery).apply()
                    } else if (active?.sensor != prompt.sensor) {
                        cancel(context)
                        return@withLock
                    }
                    active = prompt
                    if (ticket != generation.get()) cancel(context)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.stack("CalibrationReminder", "Skipping reminder", e)
            }
        }
    }

    // "Fewer readings" can leave the display on a completed bucket. Never
    // borrow that bucket's calibrated value or trend for the incoming sample.
    internal fun displayForReading(
        shown: CurrentDisplaySource.Snapshot,
        time: Long,
        resolveLive: () -> CurrentDisplaySource.Snapshot?,
    ): CurrentDisplaySource.Snapshot? {
        if (shown.timeMillis == time) return shown
        if (shown.timeMillis > time) return null
        return resolveLive()?.takeIf {
            it.timeMillis == time && it.sensorId == shown.sensorId &&
                it.viewMode == shown.viewMode && it.isMmol == shown.isMmol
        }
    }

    private suspend fun evaluate(
        config: ReminderSettings, reading: LiveReadingLanes, rate: Float, time: Long,
        shown: CurrentDisplaySource.Snapshot, now: Long, ticket: Long,
    ): Prompt? {
        val sensor = SensorIdentity.resolveAppSensorId(shown.sensorId) ?: return null
        val raw = shown.viewMode == 1 || shown.viewMode == 3
        if (now - time !in 0 until MAX_AGE || reading.isResolved || abs(rate) >= 1f ||
            !SensorIdentity.isUsableSensorId(sensor) || shown.isMmol != (Applic.unit == 1) ||
            !CalibrationManager.isCalibrationStateLoaded() || !CalibrationManager.isEnabledForMode(raw, sensor)
        ) return null
        val lastCalibration = CalibrationManager.getVisibleCalibrations(raw, sensor).maxOfOrNull { it.timestamp }
        if (!config.due(now, lastCalibration, 0L)) return null
        val display = displayForReading(shown, time) {
            CurrentDisplaySource.resolveIncomingReading(
                reading, rate, time, shown.sensorId, shown.sensorGen, preferIncomingSample = true,
            )
        } ?: return null
        if (display.primaryValue !in Natives.targetlow()..Natives.targethigh() || !(abs(display.rate) < 1f)) return null
        val history = HistoryRepository().getHistoryForSensorOrNull(sensor, time - CalibrationReminderPolicy.LOOKBACK)
            ?: return null
        if (history.any { it.source != GlucoseReadingSource.SENSOR || !SensorIdentity.matches(it.sensorSerial, sensor) }) return null
        val live = SensorLanes(time, reading.stockAuto, reading.stockRaw)
        val samples = history.map {
            val point = it.inDisplayUnit(display.isMmol)
            SensorLanes(point.timestamp, point.value, point.rawValue)
        }.sortedBy { it.timestamp }
        if (IntegratedStockBaseline.isAtFloor(sensor, time, withinMs = MINUTE) ||
            samples.any { IntegratedStockBaseline.isAtFloor(sensor, it.timestamp, withinMs = MINUTE) } ||
            !CalibrationReminderPolicy.stable(samples, live, raw, display.isMmol)
        ) return null
        val entries = JournalRepository().getEntriesOverlapping(now - CalibrationReminderPolicy.RECOVERY, now)
        if (entries.any { CalibrationReminderPolicy.conflicts(it.type, it.timestamp, it.durationMinutes, now) }) return null
        return Prompt(sensor, live, display.viewMode, display.isMmol, ticket)
    }

    internal fun post(context: Context, timeout: Long): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!manager.areNotificationsEnabled()) return false
        val title = context.getString(R.string.calibration_reminder)
        manager.createNotificationChannel(NotificationChannel(ROUTE, title, NotificationManager.IMPORTANCE_DEFAULT))
        if (manager.getNotificationChannel(ROUTE)?.importance == NotificationManager.IMPORTANCE_NONE) return false
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra(PendingNavigation.EXTRA_ROUTE, ROUTE)
        val text = context.getString(R.string.calibration_reminder_text)
        val notification = NotificationCompat.Builder(context, ROUTE)
            .setSmallIcon(R.drawable.novalue)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setTimeoutAfter(timeout)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(context, ID, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .extend(NotificationCompat.WearableExtender().setBridgeTag(ROUTE))
            .build()
        manager.notify(ROUTE, ID, notification)
        return true
    }
}
