package tk.glucodata.ui.warmup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import tk.glucodata.R
import tk.glucodata.ui.SettingsSearchAnchors
import tk.glucodata.ui.components.AppScaffold
import tk.glucodata.ui.components.AppTopBar
import tk.glucodata.ui.components.CardPosition
import tk.glucodata.ui.components.SettingsSwitchItem
import tk.glucodata.ui.components.scrollsUnderTopBar
import tk.glucodata.ui.symbols.Symbols
import tk.glucodata.warmup.WarmupOutput

internal val WarmupOutput.title: Int get() = when (this) {
    WarmupOutput.NIGHTSCOUT -> R.string.nightscout_settings_title
    WarmupOutput.LIBREVIEW -> R.string.exchange_toggle_libreview
    WarmupOutput.WEB_SERVER -> R.string.webserver
    WarmupOutput.HEALTH_CONNECT -> R.string.health_connect_title
    WarmupOutput.DEXCOM_SHARE -> R.string.dexcom_share_title
    WarmupOutput.SYAI -> R.string.syai_cloud
    WarmupOutput.LUMIFLEX -> R.string.lumiflex_cloud_title
    WarmupOutput.OUTBOUND_API -> R.string.outbound_api_title
    WarmupOutput.XDRIP -> R.string.exchange_toggle_xdrip_broadcast
    WarmupOutput.XDRIP_FOLLOWER -> R.string.xdrip_follower_title
    WarmupOutput.PATCHED_LIBRE -> R.string.exchange_toggle_patched_libre
    WarmupOutput.JUGGLUCO -> R.string.exchange_toggle_glucodata
    WarmupOutput.WEAR_INT -> R.string.exchange_toggle_watchdrip
    WarmupOutput.GADGETBRIDGE -> R.string.exchange_toggle_gadgetbridge
    WarmupOutput.GARMIN -> R.string.kerfstok
}

@Composable
internal fun NightscoutWarmupSwitch(enabled: Boolean) {
    val preferences = rememberWarmupPreferences()
    SettingsSwitchItem(
        title = stringResource(R.string.warmup_outputs),
        checked = preferences.observe().shares(WarmupOutput.NIGHTSCOUT),
        onCheckedChange = { preferences.share(WarmupOutput.NIGHTSCOUT, it) },
        icon = Symbols.HourglassEmptyFilled,
        enabled = enabled,
        position = CardPosition.MIDDLE,
        searchAnchor = SettingsSearchAnchors.forRow(R.string.warmup_outputs),
    )
}

@Composable
internal fun WarmupSharingScreen(onBack: () -> Unit) {
    val preferences = rememberWarmupPreferences()
    val settings = preferences.observe()
    AppScaffold(topBar = {
        AppTopBar(title = stringResource(R.string.warmup_outputs), onNavigateBack = onBack)
    }) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding)
                .verticalScroll(rememberScrollState().scrollsUnderTopBar())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            WarmupOutput.entries.forEachIndexed { index, output ->
                SettingsSwitchItem(
                    title = stringResource(output.title),
                    checked = settings.shares(output),
                    onCheckedChange = { preferences.share(output, it) },
                    position = when (index) {
                        0 -> CardPosition.TOP
                        WarmupOutput.entries.lastIndex -> CardPosition.BOTTOM
                        else -> CardPosition.MIDDLE
                    },
                    modifier = Modifier.widthIn(max = 600.dp),
                )
            }
        }
    }
}
