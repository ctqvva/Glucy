package tk.glucodata.ui

import android.app.NotificationManager
import android.graphics.Bitmap
import androidx.core.app.NotificationCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import tk.glucodata.Applic
import tk.glucodata.R
import tk.glucodata.data.calibration.CalibrationReminder
import tk.glucodata.data.calibration.ReminderSettings
import tk.glucodata.drivers.libre3.Libre3ReviewApplication
import tk.glucodata.drivers.libre3.Libre3ReviewNatives
import tk.glucodata.ui.calibration.CalibrationReminderCard

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Libre3ReviewApplication::class, shadows = [Libre3ReviewNatives::class],
    qualifiers = "en-w412dp-h900dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CalibrationReminderCardTests {
    @get:Rule val compose = createComposeRule()
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun offByDefaultAndChangesPersist() {
        show(ThemeMode.LIGHT, 412)
        val toggle = compose.onNodeWithText(app.getString(R.string.calibration_reminder))
        toggle.assertIsOff()
        capture("off")
        toggle.performClick()
        compose.onNodeWithText(app.getString(R.string.calibration_reminder_interval)).assertIsDisplayed()
        compose.onNodeWithText(app.getString(R.string.stats_duration_hours, 12)).performClick()
        assertEquals(ReminderSettings(enabled = true, hours = 12), CalibrationReminder.settings(app))
        capture("on")
        compose.onNodeWithText(app.getString(R.string.active_time_range_title)).performClick()
        compose.onNodeWithText(app.getString(R.string.start)).assertDoesNotExist()
        toggle.performClick()
        assertEquals(ReminderSettings(hours = 12, limited = false), CalibrationReminder.settings(app))
    }

    @Test fun postsOnlyWhenAllowedAndRoutesToCalibrationWithoutAcknowledgingAlarms() {
        val manager = app.getSystemService(NotificationManager::class.java)!!
        shadowOf(manager).setNotificationsEnabled(false)
        assertFalse(CalibrationReminder.post(app, 60_000L))
        shadowOf(manager).setNotificationsEnabled(true)
        assertTrue(CalibrationReminder.post(app, 60_000L))
        val notification = manager.activeNotifications.single().notification
        assertEquals(60_000L, notification.timeoutAfter)
        assertEquals("calibration_reminder", NotificationCompat.WearableExtender(notification).bridgeTag)
        val intent = shadowOf(notification.contentIntent).savedIntent
        assertEquals(CalibrationReminder.ROUTE, intent.getStringExtra(PendingNavigation.EXTRA_ROUTE))
        assertEquals(setOf(PendingNavigation.EXTRA_ROUTE), intent.extras!!.keySet())
    }

    @Test fun narrowDarkLargeTextRtl() {
        CalibrationReminder.save(app, ReminderSettings(enabled = true))
        show(ThemeMode.DARK, 320, rtl = true)
        compose.onNodeWithText(app.getString(R.string.active_time_range_title)).assertIsDisplayed()
        capture("rtl")
    }

    private fun show(theme: ThemeMode, width: Int, rtl: Boolean = false) {
        Applic.app = app as Applic
        compose.setContent {
            JugglucoTheme(theme) {
                CompositionLocalProvider(
                    LocalDensity provides Density(2f, if (rtl) 1.3f else 1f),
                    LocalLayoutDirection provides if (rtl) LayoutDirection.Rtl else LayoutDirection.Ltr,
                ) {
                    Box(Modifier.width(width.dp).testTag("card").padding(16.dp)) {
                        CalibrationReminderCard(calibrationEnabled = true)
                    }
                }
            }
        }
    }

    private fun capture(state: String) {
        val file = File("build/outputs/layout-regressions/calibration-reminder-$state.png")
        file.parentFile?.mkdirs()
        file.outputStream().use {
            compose.onNodeWithTag("card").captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it)
        }
    }
}
