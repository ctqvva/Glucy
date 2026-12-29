package tk.glucodata.ui.warmup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import tk.glucodata.CurrentDisplaySource
import tk.glucodata.Notify
import tk.glucodata.R
import tk.glucodata.SensorIdentity
import tk.glucodata.data.HistoryRepository
import tk.glucodata.ui.symbols.Symbols

internal data class WarmupNotice(val elapsed: Int, val skip: () -> Unit)

@Composable
internal fun rememberWarmupNotice(
    session: WarmupSession?,
    snapshot: CurrentDisplaySource.Snapshot?,
): WarmupNotice? {
    if (session == null || snapshot == null || !SensorIdentity.matches(snapshot.sensorId, session.serial)) return null
    val preferences = rememberWarmupPreferences()
    val settings = preferences.observe()
    val mode = settings.mode
    val readingMs = snapshot.timeMillis
    if (!settings.enabled || settings.skipped(session) || readingMs < session.startMs ||
        !session.activeAt(mode, System.currentTimeMillis())
    ) return null

    return key(session, mode) {
        val now by produceState(System.currentTimeMillis(), readingMs) {
            do {
                value = System.currentTimeMillis()
                val remaining = minOf(
                    session.startMs + session.durationMs(mode) - value,
                    readingMs + Notify.glucosetimeout - value,
                )
                if (remaining <= 0L) break
                delay(minOf(remaining, MINUTE_MS - (value - session.startMs) % MINUTE_MS))
            } while (true)
        }
        if (!session.activeAt(mode, now) || now - readingMs !in 0 until Notify.glucosetimeout) return@key null
        // One bounded, sensor-only query on a new measurement. Never use a smoothed
        // chart, imported rows, or the previous primary's trend as readiness evidence.
        val settled by produceState<Boolean?>(null, readingMs) {
            value = mode != WarmupMode.VENDOR && withContext(Dispatchers.IO) {
                val points = HistoryRepository().getHistoryForSensor(session.serial, session.startMs, readingMs)
                session.settled(mode, points, readingMs)
            }
        }
        if (settled != false) null else WarmupNotice(((now - session.startMs) / MINUTE_MS).toInt()) {
            preferences.skip(session, System.currentTimeMillis())
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WarmupRow(
    notice: WarmupNotice,
    restricted: Boolean,
    modifier: Modifier = Modifier,
    sensorName: String? = null,
) {
    FlowRow(
        modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.padding(top = 8.dp, bottom = 8.dp, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Symbols.HourglassEmptyFilled, contentDescription = null, modifier = Modifier.size(20.dp))
            Text(
                listOfNotNull(sensorName, stringResource(R.string.sensor_warming_up),
                    stringResource(R.string.minutes_short_format, notice.elapsed)).joinToString(" · "),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!restricted) {
            TextButton(onClick = notice.skip, shapes = ButtonDefaults.shapes()) { Text(stringResource(R.string.warmup_skip)) }
        }
    }
}
