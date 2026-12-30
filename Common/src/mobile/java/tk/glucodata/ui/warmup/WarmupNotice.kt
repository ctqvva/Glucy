package tk.glucodata.ui.warmup

import tk.glucodata.warmup.*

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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import tk.glucodata.SensorWarmup
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import tk.glucodata.R
import tk.glucodata.ui.symbols.Symbols

internal data class WarmupNotice(
    val elapsed: Int,
    val local: Boolean = true,
    val skipPending: Boolean = false,
    val waitingForWatch: Boolean = false,
    val skip: () -> Unit,
)

@Composable
internal fun rememberWarmupNotice(session: WarmupSession?): WarmupNotice? {
    if (session == null) return null
    val revision by SensorWarmup.revision.collectAsStateWithLifecycle()
    val settings = rememberWarmupPreferences().observe()
    val window = remember(session, revision, settings) { SensorWarmup.window(session) }
    if (window == null) {
        if (settings.enabled && settings.delayedMask != 0) {
            LaunchedEffect(session, settings) { SensorWarmup.register(session) }
        }
        return null
    }
    if (window.finished || window.delayed.last().mask == 0) return null
    val now by produceState(System.currentTimeMillis(), window) {
        while (value < window.until) {
            delay(minOf(window.until - value, MINUTE_MS - (value - session.startMs) % MINUTE_MS))
            value = System.currentTimeMillis()
        }
    }
    if (now < window.start) return null
    return WarmupNotice(
        elapsed = ((now - window.start) / MINUTE_MS).toInt(),
        local = window.hides(window.until - 1),
        skipPending = window.skipRequested,
        waitingForWatch = window.awaitingOwner && (now >= window.until || window.skipRequested),
    ) {
        SensorWarmup.skip(session)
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
            val status = when {
                notice.waitingForWatch -> stringResource(R.string.warmup_waiting_watch)
                notice.local -> stringResource(R.string.sensor_warming_up)
                else -> stringResource(R.string.exchanges)
            }
            val elapsed = if (notice.waitingForWatch) null else stringResource(R.string.minutes_short_format, notice.elapsed)
            Text(
                listOfNotNull(sensorName, status, elapsed).joinToString("  "),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (!restricted) {
            TextButton(onClick = notice.skip, enabled = !notice.skipPending, shapes = ButtonDefaults.shapes()) {
                Text(stringResource(R.string.warmup_skip))
            }
        }
    }
}
