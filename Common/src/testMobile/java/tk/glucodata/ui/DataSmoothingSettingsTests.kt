package tk.glucodata.ui

import android.app.Application
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.DataSmoothing
import tk.glucodata.R

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DataSmoothingSettingsTests {
    @get:Rule val compose = createComposeRule()

    private val initial = DataSmoothing.Targets(chart = true, current = false, sent = false, fewerSent = true)
    private var targets by mutableStateOf(initial)
    private var causal by mutableStateOf(true)
    private val app get() = RuntimeEnvironment.getApplication()

    private fun show(minutes: Int = 3) {
        compose.setContent {
            MaterialTheme {
                DataSmoothingSettingsContent(
                    smoothingMinutes = minutes, lastEnabledMinutes = 3, targets = targets, causal = causal,
                    onEnabledChange = {}, onMinutesChange = {}, onTargetsChange = { targets = it },
                    onCausalChange = { causal = it }, onNavigateBack = {}
                )
            }
        }
    }

    private fun active(scope: Int) = compose.onNodeWithText(
        app.getString(R.string.data_smoothing_causal_active, app.getString(scope))
    )

    @Test
    @Config(qualifiers = "ru-w360dp-h720dp-mdpi")
    fun fewerSentDoesNotActivateKalmanAndSentSmoothingLeavesOtherChoicesAlone() {
        show()
        val current = app.getString(R.string.data_smoothing_target_current_title)
        val sent = app.getString(R.string.data_smoothing_target_sent_title)
        val prompt = app.getString(R.string.data_smoothing_causal_inactive, current, sent)
        compose.onNodeWithText(prompt).assertExists()
        compose.onNodeWithText(sent).performScrollTo().assertIsOff().performClick()
        compose.onNodeWithText(prompt).assertDoesNotExist()
        active(R.string.data_smoothing_exchange_only_title).assertIsOn()
        compose.onNodeWithText(current).assertIsEnabled().assertIsOff()
        compose.runOnIdle { assertEquals(initial.copy(sent = true), targets) }
        compose.onNodeWithText(current).performScrollTo().performClick()
        active(R.string.data_smoothing_scope_current_and_sent).assertIsOn()
        compose.onNodeWithText(sent).performScrollTo().performClick()
        active(R.string.data_smoothing_scope_current_only).assertIsOn()
    }

    @Test
    fun kalmanDoesNotClaimWindowAveragingOrChangeTheFiveMinuteLimit() {
        targets = initial.copy(chart = false, sent = true)
        show(minutes = 13)
        compose.onNodeWithText(app.getString(R.string.data_smoothing_exchange_only_title)).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_collapse_desc_match, 5)).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_causal_title)).performScrollTo().performClick()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_causal_desc)).assertIsOff()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_on_desc, 13)).assertExists()
        compose.onNodeWithText(app.getString(R.string.data_smoothing_collapse_desc_capped, 13)).assertExists()
    }
}
