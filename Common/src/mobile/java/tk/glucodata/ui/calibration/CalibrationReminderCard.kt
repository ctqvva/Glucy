package tk.glucodata.ui.calibration

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.res.stringResource
import tk.glucodata.R
import tk.glucodata.data.calibration.CalibrationReminder
import tk.glucodata.data.calibration.ReminderSettings
import tk.glucodata.ui.SettingsSearchAnchors
import tk.glucodata.ui.alerts.ExpressiveExpandableHeader
import tk.glucodata.ui.alerts.TimeChip
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.DisclosingSwitchCard
import tk.glucodata.ui.components.SettingsChoice
import tk.glucodata.ui.symbols.Symbols

@Composable
internal fun CalibrationReminderCard(calibrationEnabled: Boolean) {
    val context = LocalContext.current
    var settings by remember { mutableStateOf(CalibrationReminder.settings(context)) }
    fun save(next: ReminderSettings) {
        CalibrationReminder.save(context, next)
        settings = next
    }
    DisclosingSwitchCard(
        title = stringResource(R.string.calibration_reminder),
        searchAnchor = SettingsSearchAnchors.forRow(R.string.calibration_reminder),
        subtitle = stringResource(R.string.calibration_reminder_summary),
        subtitleMaxLines = 3,
        icon = Symbols.NotificationsFilled,
        position = CardPosition.SINGLE,
        checked = settings.enabled,
        enabled = calibrationEnabled || settings.enabled,
        onCheckedChange = { save(settings.copy(enabled = it)) },
    ) {
        val options = listOf(12, 24)
        SettingsChoice(
            title = stringResource(R.string.calibration_reminder_interval),
            searchAnchor = SettingsSearchAnchors.forRow(R.string.calibration_reminder_interval),
            options = options,
            labels = options.map { stringResource(R.string.stats_duration_hours, it) },
            selectedOption = settings.hours,
            onOptionSelected = { save(settings.copy(hours = it)) },
        )
        ExpressiveExpandableHeader(
            title = stringResource(R.string.active_time_range_title),
            enabled = settings.limited,
            onEnabledChange = { save(settings.copy(limited = it)) },
        )
        if (settings.limited) {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TimeChip(stringResource(R.string.start), settings.start / 60, settings.start % 60) { h, m ->
                    save(settings.copy(start = h * 60 + m))
                }
                TimeChip(stringResource(R.string.end), settings.end / 60, settings.end % 60) { h, m ->
                    save(settings.copy(end = h * 60 + m))
                }
            }
        }
    }
}
