package tk.glucodata

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.drivers.ManagedSensorUiFamily
import tk.glucodata.drivers.sibionics.SibionicsBleManager
import tk.glucodata.drivers.sibionics.SibionicsRegistry

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [ManagedMirrorMaterializationNative::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class ManagedMirrorMaterializationTests {
    private val app get() = RuntimeEnvironment.getApplication() as Applic
    private val sensor = ManagedMirrorMaterializationNative.sensor
    private lateinit var holder: SensorBluetooth
    private var oldHolder: SensorBluetooth? = null
    private var oldApp: Applic? = null
    private var oldRoster = emptyList<SuperGattCallback>()

    @Before fun init() {
        oldHolder = SensorBluetooth.blueone
        oldApp = Applic.app
        oldRoster = SensorBluetooth.mygatts().toList()
        Applic.app = app
        SensorBluetooth.gattcallbacks.clear()
        holder = SensorBluetooth()
        SensorBluetooth.blueone = holder
        ManagedMirrorMaterializationNative.reset()
        SensorIdentity.invalidateCaches()
    }

    @After fun finish() {
        SensorBluetooth.gattcallbacks.forEach { it.free() }
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.gattcallbacks.addAll(oldRoster)
        SensorBluetooth.blueone = oldHolder
        Applic.app = oldApp
        SensorIdentity.invalidateCaches()
    }

    private fun provision(): Boolean {
        val registry = SibionicsRegistry
        val setup = registry.localHandoffSetup(app, sensor)
        val record = "$sensor|12:23:34:45:56:67|test|${setup.variant.id}|${setup.shortCode}||"
        val wire = JSONObject().put("version", 1).put("takeover", true).put("refresh", true)
            .put("managedSensorId", sensor).put("entries", JSONArray().put(JSONObject()
                .put("prefs", "tk.glucodata_preferences").put("key", registry.HANDOFF_RECORDS_KEY)
                .put("type", "stringSet").put("value", JSONArray(listOf(record))))).toString().toByteArray()
        return ManagedSensorHandoff.applyIncomingForDirect(app, wire, sensor)
    }

    private fun mirror(): SuperGattCallback =
        holder.getGattCallback(ManagedMirrorMaterializationNative.short, 41L).also {
            assertTrue(it is Libre2GattCallback)
            SensorBluetooth.gattcallbacks.add(it)
        }

    @Test fun historyBeforeSetupReplacesOnlyTheGenericMirrorAndDoesNotDialBeforeTheRoute() {
        val placeholder = mirror()
        val unrelated = holder.getGattCallback("OTHERLIBRE2", 99L).also {
            SensorBluetooth.gattcallbacks.add(it)
        }
        assertTrue(provision())
        val roster = SensorBluetooth.mygatts()
        val actual = roster.first { SensorIdentity.matches(it.SerialNumber, sensor) }
        assertTrue(actual is SibionicsBleManager)
        assertEquals("12:23:34:45:56:67", actual.mActiveDeviceAddress)
        assertSame(unrelated, roster[1])
        assertEquals(2, roster.size)
        assertEquals(listOf(41L), ManagedMirrorMaterializationNative.freed)
        assertEquals(0L, placeholder.dataptr)
        assertEquals(0L, actual.dataptr) // managed driver owns native mirror writes itself
        assertFalse(holder.bluetoothStarted)
        assertFalse(actual.connectScheduled())
        // Repeated setup materialization must neither replace the real driver nor free another wrapper.
        SensorBluetooth.ensurePersistedManagedCallbacks()
        assertSame(actual, SensorBluetooth.mygatts()[0])
        assertEquals(listOf(41L), ManagedMirrorMaterializationNative.freed)
    }

    @Test fun aProvisionedNativeCollectorCannotBeReplacedByALooseManagedAlias() {
        ManagedMirrorMaterializationNative.isShell = false
        val live = mirror()
        assertTrue(provision())
        assertSame(live, SensorBluetooth.mygatts().single())
        assertEquals(41L, live.dataptr)
        assertTrue(ManagedMirrorMaterializationNative.freed.isEmpty())
    }

    @Test fun aStaleOrUnrelatedNativePointerCannotAuthorizeReplacementEvenWithMatchingSerial() {
        ManagedMirrorMaterializationNative.pointerIndex = 99
        val unrelated = mirror()
        assertTrue(provision())
        assertSame(unrelated, SensorBluetooth.mygatts().single())
        assertEquals(41L, unrelated.dataptr)
        assertTrue(ManagedMirrorMaterializationNative.freed.isEmpty())
    }

    @Test fun replacementDoesNotFreeAWrapperKeptByAnotherCallback() {
        val old = mirror()
        val keeper = object : SuperGattCallback("UNRELATED", 41L, 0) {}
        SensorBluetooth.gattcallbacks.add(keeper)
        assertTrue(provision())
        assertTrue(SensorBluetooth.mygatts()[0] is SibionicsBleManager)
        assertEquals(0L, old.dataptr)
        assertSame(keeper, SensorBluetooth.mygatts()[1])
        assertEquals(41L, keeper.dataptr)
        assertTrue(ManagedMirrorMaterializationNative.freed.isEmpty())
    }

    @Test fun aDifferentDriverIsNeverReplacedEvenWhenItsNativeSlotLooksLikeAShell() {
        val existing = object : SuperGattCallback(ManagedMirrorMaterializationNative.short, 41L, 0) {}
        SensorBluetooth.gattcallbacks.add(existing)
        assertTrue(provision())
        assertSame(existing, SensorBluetooth.mygatts().single())
        assertTrue(ManagedMirrorMaterializationNative.freed.isEmpty())
    }

    @Test fun existingLocalReadingProtectsEvenAShellLookingCallback() {
        val live = mirror()
        live.charcha[0] = 123456L
        assertTrue(provision())
        assertSame(live, SensorBluetooth.mygatts().single())
        assertTrue(ManagedMirrorMaterializationNative.freed.isEmpty())
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class ManagedMirrorMaterializationNative {
    companion object {
        const val sensor = "SIBI:123ABC45678"
        const val short = "123ABC45678"
        var isShell = true
        var pointerIndex = 5
        val freed = mutableListOf<Long>()
        fun reset() { isShell = true; pointerIndex = 5; freed.clear() }
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun getLibreVersion(ptr: Long) = 2
        @JvmStatic @Implementation fun getSensorIndex(id: String): Int = if (id == sensor || id == short) 5 else -1
        @JvmStatic @Implementation fun getSensorIndexFromDataPtr(p: Long): Int = if (p == 41L) pointerIndex else -1
        @JvmStatic @Implementation fun resolveFullSensorName(id: String): String? =
            sensor.takeIf { id == sensor || id == short }
        @JvmStatic @Implementation fun isManagedMirrorPlaceholder(ptr: Long, familyCode: Int): Boolean =
            isShell && ptr == 41L && familyCode == ManagedSensorUiFamily.SIBIONICS.nativeCode
        @JvmStatic @Implementation fun freedataptr(ptr: Long) { if (ptr != 0L) freed += ptr }
        @JvmStatic @Implementation fun activeSensors() = emptyArray<String>()
    }
}
