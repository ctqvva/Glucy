package tk.glucodata.ui.warmup

import tk.glucodata.warmup.*

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.R
import tk.glucodata.SensorWarmup
import tk.glucodata.ui.theme.AppTypography

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class, qualifiers = "en-w360dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WarmupScreenTests {
    @get:Rule val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()
    private fun save(name: String) {
        val file = File("build/outputs/layout-regressions/warmup-$name.png")
        file.parentFile?.mkdirs()
        file.outputStream().use {
            compose.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }

    private fun screen(narrow: Boolean = false) {
        compose.setContent {
            CompositionLocalProvider(
                LocalDensity provides Density(1f, if (narrow) 1.35f else 1f),
                LocalLayoutDirection provides if (narrow) LayoutDirection.Rtl else LayoutDirection.Ltr,
            ) {
                MaterialTheme(colorScheme = if (narrow) darkColorScheme() else lightColorScheme(), typography = AppTypography) {
                    var sharing by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
                    if (sharing) WarmupExchangeScreen { sharing = false }
                    else WarmupScreen(onExchange = { sharing = true }) {}
                }
            }
        }
    }

    @Test fun changingModeAndTogglingKeepsTheSelectionAcrossRecreation() {
        screen()
        fun textStart(id: Int) = compose.onNodeWithText(app.getString(id), useUnmergedTree = true)
            .getUnclippedBoundsInRoot().left
        val inset = textStart(R.string.warmup_notice)
        WarmupMode.entries.forEach { assertEquals(inset, textStart(it.title)) }
        assertEquals(inset, textStart(R.string.warmup_description))
        assertEquals(inset, textStart(R.string.exchanges))
        compose.onNodeWithText(app.getString(R.string.warmup_balanced)).assertIsSelected()
        save("default")
        compose.onNodeWithText(app.getString(R.string.warmup_range, 7, 15)).assertIsDisplayed()
        val full = app.getString(R.string.warmup_full)
        compose.onNodeWithText(full).performScrollTo().performClick()
        val switch = app.getString(R.string.warmup_notice)
        compose.onNodeWithText(switch).performScrollTo().performClick()
        compose.onNodeWithText(full).assertDoesNotExist()
        save("off")
        assertFalse(WarmupPreferences(app).read().enabled)
        compose.onNodeWithText(switch).performClick()
        compose.onNodeWithText(full).assertIsSelected()
        assertEquals(WarmupMode.FULL, WarmupPreferences(app).read().mode)
        assertEquals(0, WarmupPreferences(app).read().immediateOutputs)
    }

    @Test fun destinationsStartDelayedAndPersistIndependently() {
        screen()
        val preferences = WarmupPreferences(app)
        compose.onNodeWithText(app.getString(R.string.warmup_description)).performScrollTo().performClick()
        assertFalse(preferences.read().delayLocal)
        compose.onNodeWithText(app.getString(R.string.exchanges)).performScrollTo().performClick()
        assertTrue(WarmupOutput.entries.none(preferences.read()::shares))
        compose.onNodeWithText(app.getString(R.string.deselect_all)).performClick()
        assertTrue(WarmupOutput.entries.all(preferences.read()::shares))
        compose.onNodeWithText(app.getString(R.string.select_all)).performClick()
        assertFalse(preferences.read().delayLocal)
        fun toggle(output: WarmupOutput) {
            compose.onNodeWithText(app.getString(output.title)).performScrollTo().performClick()
        }
        toggle(WarmupOutput.LIBREVIEW)
        save("sharing")
        toggle(WarmupOutput.NIGHTSCOUT)
        compose.onNodeWithText("Garmin Connect IQ").performScrollTo().assertIsDisplayed()
        toggle(WarmupOutput.GARMIN)
        toggle(WarmupOutput.NIGHTSCOUT)
        assertEquals(WarmupOutput.LOCAL or WarmupOutput.LIBREVIEW.bit or WarmupOutput.GARMIN.bit,
            WarmupPreferences(app).read().immediateOutputs)
    }

    @Test fun nightscoutSettingsEditOnlyTheNightscoutChoice() {
        val preferences = WarmupPreferences(app)
        preferences.share(WarmupOutput.XDRIP, true)
        compose.setContent { MaterialTheme { NightscoutWarmupSwitch(enabled = true) } }
        compose.onNodeWithText(app.getString(R.string.warmup_notice)).performClick()
        assertTrue(preferences.read().shares(WarmupOutput.NIGHTSCOUT))
        assertTrue(preferences.read().shares(WarmupOutput.XDRIP))
    }

    @Test @Config(qualifiers = "ru-w320dp-h640dp-mdpi")
    fun longLabelsAreReachableInNarrowDarkRtl() {
        screen(narrow = true)
        save("rtl")
        val vendor = app.getString(R.string.warmup_vendor)
        compose.onNodeWithText(vendor).performScrollTo().assertIsDisplayed().performClick().assertIsSelected()
        save("rtl-vendor")
    }

    @Test fun overdueMirrorShowsWatchWaitUntilConfirmed() {
        SensorWarmup.initialize(app)
        val now = System.currentTimeMillis()
        val session = WarmupSession("TESTA", now - 16 * MINUTE_MS, 60 * MINUTE_MS)
        val active = WarmupWindow.begin(session, WarmupSettings(true, WarmupMode.BALANCED))
        fun receive(window: WarmupWindow) =
            SensorWarmup.receiveWindow(session.serial, SensorWarmup.encode(window).toByteArray(), localOwner = false)
        receive(active)
        compose.setContent {
            MaterialTheme {
                rememberWarmupNotice(session)?.let { WarmupRow(it, restricted = false) }
            }
        }
        val status = app.getString(R.string.warmup_waiting_watch)
        val skip = app.getString(R.string.warmup_skip)
        compose.onNodeWithText(status).assertIsDisplayed()
        compose.onNodeWithText(skip).performClick()
        compose.onNodeWithText(skip).assertIsNotEnabled()
        compose.onNodeWithText(status).assertIsDisplayed()
        compose.runOnIdle { receive(active.finish(now)) }
        compose.onNodeWithText(status).assertDoesNotExist()
    }

    @Test fun skipActionLeavesTheMasterSwitchOn() {
        compose.setContent {
            MaterialTheme(typography = AppTypography) {
                Surface {
                    var visible by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(true) }
                    if (visible) WarmupRow(WarmupNotice(4) { visible = false }, restricted = false)
                }
            }
        }
        save("notice")
        val action = app.getString(R.string.warmup_skip)
        compose.onNodeWithText(action).performClick()
        compose.onNodeWithText(action).assertDoesNotExist()
        assertTrue(WarmupPreferences(app).read().enabled)
    }
}
