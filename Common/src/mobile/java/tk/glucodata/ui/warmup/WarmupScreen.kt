package tk.glucodata.ui.warmup

import tk.glucodata.warmup.*

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.MasterSwitchCard
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.IconTileDefaults
import tk.glucodata.ui.components.SettingsItem
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols

internal val WarmupMode.title: Int get() = when (this) {
    WarmupMode.LIGHT -> R.string.warmup_light
    WarmupMode.BALANCED -> R.string.warmup_balanced
    WarmupMode.FULL -> R.string.warmup_full
    WarmupMode.VENDOR -> R.string.warmup_vendor
}

@Composable
internal fun WarmupScreen(onExchange: () -> Unit, onBack: () -> Unit) {
    val preferences = rememberWarmupPreferences()
    WarmupContent(preferences.observe(), preferences::enable, preferences::select, preferences::delayLocal, onExchange, onBack)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun WarmupContent(
    settings: WarmupSettings,
    onEnable: (Boolean) -> Unit,
    onSelect: (WarmupMode) -> Unit,
    onDelayLocal: (Boolean) -> Unit,
    onExchange: () -> Unit,
    onBack: () -> Unit,
) {
    AppScaffold(topBar = {
        AppTopBar(title = stringResource(R.string.warmup_title), onNavigateBack = onBack)
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            MasterSwitchCard(
                title = stringResource(R.string.warmup_notice),
                checked = settings.enabled,
                onCheckedChange = onEnable,
                icon = Symbols.HourglassEmptyFilled,
                modifier = Modifier.widthIn(max = 600.dp),
            )
            if (settings.enabled) {
                Column(
                    Modifier.widthIn(max = 600.dp).fillMaxWidth().selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                ) {
                    WarmupMode.entries.forEachIndexed { index, mode ->
                        val chosen = mode == settings.mode
                        SegmentedListItem(
                            onClick = { onSelect(mode) },
                            modifier = Modifier.fillMaxWidth().semantics {
                                role = Role.RadioButton
                                selected = chosen
                            },
                            shapes = ListItemDefaults.segmentedShapes(index, WarmupMode.entries.size),
                            colors = ListItemDefaults.segmentedColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            ),
                            verticalAlignment = Alignment.CenterVertically,
                            leadingContent = {
                                Box(Modifier.width(IconTileDefaults.Size), contentAlignment = Alignment.Center) {
                                    RadioButton(selected = chosen, onClick = null)
                                }
                            },
                            supportingContent = {
                                Text(when (mode) {
                                    WarmupMode.LIGHT -> stringResource(R.string.warmup_light_detail)
                                    WarmupMode.BALANCED -> stringResource(R.string.warmup_balanced_detail)
                                    WarmupMode.FULL -> stringResource(R.string.warmup_full_detail)
                                    WarmupMode.VENDOR -> stringResource(R.string.warmup_vendor_detail)
                                })
                            },
                        ) {
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                itemVerticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(stringResource(mode.title), style = MaterialTheme.typography.titleMediumEmphasized)
                                if (mode != WarmupMode.VENDOR) {
                                    Text(
                                        stringResource(R.string.warmup_range, mode.minimumMinutes, mode.limitMinutes),
                                        style = MaterialTheme.typography.labelLarge.copy(textDirection = TextDirection.Ltr),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
                Column(
                    Modifier.widthIn(max = 600.dp).fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                ) {
                    SettingsSwitchItem(
                        title = stringResource(R.string.warmup_description),
                        checked = settings.delayLocal,
                        onCheckedChange = onDelayLocal,
                        icon = Symbols.SensorsFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.TOP,
                    )
                    val delayed = WarmupOutput.entries.filterNot(settings::shares)
                    SettingsItem(
                        title = stringResource(R.string.exchanges),
                        subtitle = when (delayed.size) {
                            0 -> stringResource(R.string.off)
                            1 -> stringResource(delayed.single().title)
                            else -> "${delayed.size} / ${WarmupOutput.entries.size}"
                        },
                        onClick = onExchange,
                        trailingContent = {
                            Icon(Symbols.ChevronRightFilled, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        },
                        icon = Symbols.SwapHorizFilled,
                        iconTint = MaterialTheme.colorScheme.primary,
                        position = CardPosition.BOTTOM,
                    )
                }
            }
        }
    }
}
