package tk.glucodata

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = GluciferSenderSnapshotTests.TestApplication::class,
    shadows = [GluciferSenderSnapshotTests.NativeSensor::class])
class GluciferSenderSnapshotTests {
    class TestApplication : Applic() { override fun onCreate() {} }
    private val now = 1_788_650_000_000L
    private lateinit var context: Context

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSensor {
        companion object {
            var start = 1_788_650_000_000L
            var warmupMinutes = 62
            var warmupSensor: String? = null
            @JvmStatic @Implementation fun str2sensorptr(name: String): Long = 1L
            @JvmStatic @Implementation fun getSensorStartmsecFromSensorptr(ptr: Long): Long = start
            @JvmStatic @Implementation fun getSensorptrLibreVersion(ptr: Long): Int = 0x40
            @JvmStatic @Implementation fun getSensorWarmupMinutesByName(name: String): Int {
                warmupSensor = name
                return warmupMinutes
            }
        }
    }

    @Before fun setup() {
        context = ApplicationProvider.getApplicationContext<TestApplication>()
        Applic.app = context as TestApplication
        NativeSensor.start = now
        NativeSensor.warmupMinutes = 62
        NativeSensor.warmupSensor = null
    }

    @Test fun removingOrRepurposingADestinationPurgesOnlyItsPrivateState() {
        val prefs = context.getSharedPreferences("glucifer_sender", 0)
        val keep = OutboundApiSettings.createDestination(OutboundApiSettings.PRESET_GLUCIFER)
            .copy(id = "keep", enabled = false, url = "https://ha.example/api/webhook/keep")
        val changed = keep.copy(id = "changed", url = "https://ha.example/api/webhook/new")
        val custom = OutboundApiSettings.createDestination(OutboundApiSettings.PRESET_CUSTOM_JSON).copy(id = "custom")
        val editor = prefs.edit().clear()
        for (id in listOf("keep", "remove", "custom", "changed")) {
            for (prefix in listOf("", "history:", "journal:")) {
                val key = if (prefix.isEmpty()) "receiver" else "url"
                editor.putString(prefix + id, """{"$key":"https://ha.example/api/webhook/$id","pending":"private"}""")
            }
        }
        editor.commit()
        GluciferSender.prune(context, listOf(keep, custom, changed))
        assertEquals(setOf("keep", "history:keep", "journal:keep"), prefs.all.keys)
        GluciferSender.prune(context, emptyList())
        assertTrue(prefs.all.isEmpty())
    }

    @Test fun cachedRawGlucoseKeepsItsCaptureUnitsAcrossUnitChanges() {
        val originalUnit = Applic.unit
        try {
            for ((captureUnit, raw, expected) in listOf(Triple(1, 6f, 108.1092f), Triple(0, 108f, 108f))) {
                Applic.unit = captureUnit
                val captured = OutboundApi.Reading("id", "", "sensor", "", raw.toDouble(), 108,
                    Float.NaN, 0, raw, 0f, 0, "Flat", 0f, now, 0, 0, false)
                Applic.unit = 1 - captureUnit
                val cached = GluciferSender.selectReading(captured, null, now + 1000, 300000)!!
                val values = GluciferSender.optionalValues(context, cached, setOf("raw_mgdl"), now)
                assertEquals(expected, values["raw_mgdl"] as Float, 0.0001f)
                assertEquals(expected / 18.0182f, cached.rawGlucoseMmol, 0.0001f)
            }
        } finally { Applic.unit = originalUnit }
    }

    @Test fun nativeWarmupUsesTheStoredDurationAtBothG7Boundaries() {
        val reading = OutboundApi.Reading("id", "", "g7-test", "108", 108.0, 108,
            Float.NaN, 0, Float.NaN, 0f, 0, "Flat", 0f, now, 0x40, 0, false)
        fun warming(minutes: Int) = GluciferSender.optionalValues(
            context, reading, setOf("sensor_warmup"), now + minutes * 60_000L)["sensor_warmup"]
        assertEquals(true, warming(30))
        assertEquals(true, warming(61))
        assertEquals(false, warming(62))
        assertEquals("g7-test", NativeSensor.warmupSensor)
        NativeSensor.warmupMinutes = 30
        assertEquals(true, warming(29))
        assertEquals(false, warming(30))
    }
}
