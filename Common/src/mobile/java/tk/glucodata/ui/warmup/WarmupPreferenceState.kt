package tk.glucodata.ui.warmup

import tk.glucodata.warmup.*

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

@Composable
internal fun rememberWarmupPreferences(): WarmupPreferences {
    val context = LocalContext.current
    return remember(context) { WarmupPreferences(context) }
}

@Composable
internal fun WarmupPreferences.observe(): WarmupSettings {
    var state by remember(this) { mutableStateOf(read()) }
    DisposableEffect(this) {
        val unregister = observeChanges { state = read() }
        state = read()
        onDispose { unregister() }
    }
    return state
}
