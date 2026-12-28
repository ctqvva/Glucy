package tk.glucodata

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.content.Context
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowBluetoothDevice

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, WearModernOffConnectTests.DeviceStub::class])
class WearModernOffConnectTests {
    private val first = "SIBI:SYNTHADMISSION"
    private val second = "ICAN:SYNTHADMISSION"
    private val drivers = mutableListOf<Driver>()
    private var previousBlue: SensorBluetooth? = null
    private val prefs get() = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
    private val autoPrefs get() = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)

    @Implements(BluetoothDevice::class)
    class DeviceStub : ShadowBluetoothDevice() {
        @Implementation public override fun connectGatt(context: Context, autoConnect: Boolean,
            callback: BluetoothGattCallback, transport: Int): BluetoothGatt {
            attempts++
            return Shadow.newInstanceOf(BluetoothGatt::class.java)
        }
        companion object { var attempts = 0 }
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        prefs.edit().clear().commit()
        auto(false)
        previousBlue = SensorBluetooth.blueone
        SensorBluetooth.blueone = SensorBluetooth()
        shadowOf(BluetoothAdapter.getDefaultAdapter()).setEnabled(true)
        DeviceStub.attempts = 0
    }

    @After fun finish() {
        drivers.forEach { it.setPause(true); it.close() }
        prefs.edit().clear().commit()
        autoPrefs.edit().remove(AutoSensorSwitch.PREF_KEY).commit()
        SensorBluetooth.blueone = previousBlue
    }

    private class Driver(serial: String) : SuperGattCallback(serial, 1L, 0) {
        init {
            mActiveDeviceAddress = "02:00:00:00:00:42"
            mActiveBluetoothDevice = BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mActiveDeviceAddress)
        }
    }
    private fun driver(serial: String) = Driver(serial).also(drivers::add)

    private fun auto(enabled: Boolean) {
        autoPrefs.edit().putBoolean(AutoSensorSwitch.PREF_KEY, enabled).commit()
    }

    // Persist exactly the route frame's stored form, before the asynchronous
    // ownership executor sees the newly arrived/just-restored callback roster.
    private fun persist(route: WearDirectSet.Snapshot) {
        val encoded = WearDirectSet.encode(route)
        prefs.edit().putString("watch.node", "phone")
            .putString("watch.snapshot", encoded.copyOfRange(1, encoded.size).toString(Charsets.UTF_8))
            .remove("watch.active").commit()
    }

    @Test fun persistedOffCannotScheduleLateCallbackBeforeReleaseMapCatchesUp() {
        persist(WearDirectSet.Snapshot(17, false, emptyMap()))
        val late = driver(first)
        assertFalse(SensorOwnershipRuntime.hasStoodDown(first)) // no process-local release yet
        assertEquals(!Applic.isWearable, late.connectDevice(60_000L))
        assertEquals(0, DeviceStub.attempts)
    }

    @Test fun queuedConnectStillChecksPersistedOffAtGattAdmission() {
        assumeTrue(Applic.isWearable)
        val route = WearDirectSet.Snapshot(17, true, mapOf(first to 17L))
        persist(route)
        assertTrue(WearDirectSet.activateWatch("phone", route))
        val callback = driver(first)
        // This is the actual runnable connectDevice queues on Applic.scheduler.
        val queued = SuperGattCallback::class.java.getDeclaredMethod("getConnectDevice")
            .apply { isAccessible = true }.invoke(callback) as Runnable
        persist(WearDirectSet.Snapshot(18, false, emptyMap()))
        assertFalse(SensorOwnershipRuntime.hasStoodDown(first))
        queued.run()
        assertEquals(0, DeviceStub.attempts)
    }

    @Test fun activeDirectExactLaneAndAutoAndLegacyKeepTheirExistingAdmission() {
        assumeTrue(Applic.isWearable)
        val selected = driver(first)
        val unassigned = driver(second)
        // Legacy standalone still has no authoritative modern route.
        assertTrue(selected.connectDevice(60_000L))
        selected.setPause(true); selected.setPause(false)
        val route = WearDirectSet.Snapshot(17, true, mapOf(first to 17L))
        persist(route)
        assertFalse(selected.connectDevice(60_000L)) // delivered ACK required
        assertTrue(WearDirectSet.activateWatch("phone", route))
        assertTrue(selected.connectDevice(60_000L))
        assertFalse(unassigned.connectDevice(60_000L))
        selected.setPause(true); selected.setPause(false)
        auto(true)
        assertTrue(unassigned.connectDevice(60_000L))
        unassigned.setPause(true); unassigned.setPause(false)
        persist(WearDirectSet.Snapshot(18, false, emptyMap()))
        assertTrue(selected.connectDevice(60_000L)) // Auto remains an independent permission
        assertTrue(unassigned.connectDevice(60_000L))
    }
}
