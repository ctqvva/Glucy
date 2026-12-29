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
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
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
                    if (sharing) WarmupSharingScreen { sharing = false }
                    else WarmupScreen(onSharing = { sharing = true }) {}
                }
            }
        }
    }

    @Test fun changingModeAndTogglingKeepsTheSelectionAcrossRecreation() {
        screen()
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

    @Test fun destinationsStartOffAndPersistIndependently() {
        screen()
        compose.onNodeWithText(app.getString(R.string.warmup_outputs)).performScrollTo().performClick()
        val preferences = WarmupPreferences(app)
        assertEquals(0, preferences.read().immediateOutputs)
        fun toggle(output: WarmupOutput) {
            compose.onNodeWithText(app.getString(output.title)).performScrollTo().performClick()
        }
        toggle(WarmupOutput.LIBREVIEW)
        save("sharing")
        toggle(WarmupOutput.NIGHTSCOUT)
        toggle(WarmupOutput.GARMIN)
        toggle(WarmupOutput.NIGHTSCOUT)
        assertEquals(WarmupOutput.LIBREVIEW.bit or WarmupOutput.GARMIN.bit,
            WarmupPreferences(app).read().immediateOutputs)
    }

    @Test fun nightscoutSettingsEditOnlyTheNightscoutChoice() {
        val preferences = WarmupPreferences(app)
        preferences.share(WarmupOutput.XDRIP, true)
        compose.setContent { MaterialTheme { NightscoutWarmupSwitch(enabled = true) } }
        compose.onNodeWithText(app.getString(R.string.warmup_outputs)).performClick()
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
