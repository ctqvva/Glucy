package tk.glucodata.ui.journal

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.test.core.app.ApplicationProvider
import tk.glucodata.data.journal.JournalBuiltInCurveProfile
import tk.glucodata.data.journal.JournalInsulinPreset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JournalPresetDisplayNameTests {
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    private fun spanishContext(): Context {
        val configuration = Configuration(app.resources.configuration)
        configuration.setLocale(Locale("es", "ES"))
        return app.createConfigurationContext(configuration)
    }

    private fun preset(
        name: String,
        profile: JournalBuiltInCurveProfile? = JournalBuiltInCurveProfile.RAPID_GENERIC,
        builtIn: Boolean = true,
    ) = JournalInsulinPreset(
        id = 1L,
        displayName = name,
        onsetMinutes = 15,
        durationMinutes = 240,
        accentColor = 0,
        curveJson = "",
        isBuiltIn = builtIn,
        isArchived = false,
        countsTowardIob = true,
        sortOrder = 0,
        curveProfileId = profile?.storageValue,
    )

    @Test
    fun aSeededEnglishPresetNameUsesTheCurrentSpanishWording() {
        val context = spanishContext()

        assertEquals(
            "Acción rápida (genérico)",
            journalPresetDisplayName(context, preset("Rapid acting (generic)")),
        )
        assertEquals(
            "Acción prolongada (genérico)",
            journalPresetDisplayName(
                context,
                preset("Long acting (generic)", JournalBuiltInCurveProfile.LONG_BASAL_GENERIC),
            ),
        )
    }

    @Test
    fun aUserNamedPresetIsNotRewritten() {
        assertEquals(
            "NovoRapid",
            journalPresetDisplayName(spanishContext(), preset("NovoRapid")),
        )
    }
}
