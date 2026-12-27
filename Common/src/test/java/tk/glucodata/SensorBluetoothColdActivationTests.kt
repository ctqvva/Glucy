package tk.glucodata

import android.Manifest
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import tk.glucodata.drivers.medtrum.MedtrumBleManager
import tk.glucodata.drivers.medtrum.MedtrumPersistence

/** Exercise the real records-only -> start(true) transition used after a route ACK. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [ColdActivationNatives::class, ScanRetryOwnershipShadow::class])
class SensorBluetoothColdActivationTests {
    private lateinit var app: Applic
    private lateinit var manager: BluetoothManager
    private var previousApp: Applic? = null
    private var previousBlue: SensorBluetooth? = null
    private var previousAlarms: GlucoseAlarmHandler? = null
    private var previousRoster = emptyList<SuperGattCallback>()
    private var previousHardware = emptyList<Pair<java.lang.reflect.Field, Any?>>()
    private val nativeNames = arrayOf("SYNTHDEXCOM", "SYNTHACCUCK", "SYNTHCARESENS")
    private val medtrumId = "493008040"
    private val address = "02:00:00:00:00:42"

    @Before fun init() {
        // The real init path populates static Android service references.
        // Restore them to avoid leaking this sandbox's Bluetooth shadow into
        // tests that use a custom manager shadow.
        previousApp = Applic.app
        previousBlue = SensorBluetooth.blueone
        previousAlarms = SuperGattCallback.glucosealarms
        previousRoster = SensorBluetooth.mygatts()
        previousHardware = listOf("mBluetoothManager", "mBluetoothAdapter").map { name ->
            SensorBluetooth::class.java.getDeclaredField(name).let { field ->
                field.isAccessible = true
                val previous = field.get(null)
                field.set(null, null)
                field to previous
            }
        }
        app = RuntimeEnvironment.getApplication() as Applic
        Applic.app = app
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION)
        manager = app.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        shadowOf(manager.adapter).setEnabled(true)
        SensorBluetooth.blueone = null
        SensorBluetooth.gattcallbacks.clear()
        ColdActivationNatives.active = emptyArray()
        ColdActivationNatives.nativeLookups.clear()
        ScanRetryOwnershipShadow.blockedSerials.clear()
        SuperGattCallback.glucosealarms = object : GlucoseAlarmHandler {
            override fun setLossAlarm() = Unit
            override fun handlealarm() = Unit
            override fun setagealarm(numsec: Long, showtime: Long) = Unit
        }
        MedtrumPersistence.clear(app)
        SensorIdentity.invalidateCaches()
    }

    @After fun finish() {
        SensorBluetooth.destructor()
        SensorBluetooth.gattcallbacks.clear()
        MedtrumPersistence.clear(app)
        ScanRetryOwnershipShadow.blockedSerials.clear()
        ColdActivationNatives.active = emptyArray()
        previousHardware.forEach { (field, value) -> field.set(null, value) }
        SensorBluetooth.blueone = previousBlue
        SensorBluetooth.gattcallbacks.addAll(previousRoster)
        SuperGattCallback.glucosealarms = previousAlarms
        Applic.app = previousApp
        SensorIdentity.invalidateCaches()
    }

    private fun receivers(blue: SensorBluetooth): List<BroadcastReceiver?> =
        listOf("mBluetoothAdapterReceiver", "bondStateReceiver", "pairingRequestReceiver").map { name ->
            SensorBluetooth::class.java.getDeclaredField(name).let { field ->
                field.isAccessible = true
                field.get(blue) as? BroadcastReceiver
            }
        }

    private fun storeMedtrum() {
        MedtrumPersistence.setSerialNumber(app, medtrumId.toLong())
        MedtrumPersistence.setSensorId(app, medtrumId)
    }

    private inner class RecordingLink : SuperGattCallback("SYNTHRECEIVER", 0L, 0) {
        var connects = 0
        var bonds = 0
        var pairings = 0
        var startedWithReceivers = false
        var startedWithRequiredReceivers = false
        init { mActiveDeviceAddress = address }
        override fun connectDevice(delayMillis: Long): Boolean {
            connects++
            val blue = SensorBluetooth.blueone
            val registered = blue?.let(::receivers).orEmpty()
            startedWithReceivers = blue?.bluetoothStarted == true && registered.all { it != null }
            startedWithRequiredReceivers = blue?.bluetoothStarted == true && registered.take(2).all { it != null }
            return true
        }
        override fun bonded() { bonds++ }
        override fun pairingRequest(): Boolean { pairings++; return false }
    }

    @Test fun recordsOnlyNativeAndManagedRosterArmsBondingExactlyOnceAtActivation() {
        ColdActivationNatives.active = nativeNames
        storeMedtrum()
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone!!
        val roster = SensorBluetooth.mygatts()
        assertEquals(4, roster.size)
        assertTrue(roster.any { it is DexGattCallback })
        assertTrue(roster.any { it is AccuGattCallback })
        assertTrue(roster.any { it is CareSensAirGattCallback })
        assertTrue(roster.any { it is MedtrumBleManager })
        assertFalse(holder.bluetoothStarted)
        assertTrue(receivers(holder).all { it == null })
        assertFalse(SensorBluetooth.scanActiveOrPending())
        assertTrue(roster.none { it.connectScheduled() })

        // Keep real vendor callbacks from dialing in a JVM test; an allowed
        // synthetic callback records that the real radio path is now usable.
        ScanRetryOwnershipShadow.blockedSerials.addAll(nativeNames + medtrumId)
        val link = RecordingLink()
        SensorBluetooth.gattcallbacks.add(link)
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertEquals(roster + link, SensorBluetooth.mygatts())
        assertEquals(nativeNames.toList(), ColdActivationNatives.nativeLookups)
        assertTrue(link.startedWithReceivers)
        assertEquals(1, link.connects)
        val initialReceivers = receivers(holder)
        assertTrue(initialReceivers.all { it != null })

        // Prove the receivers were actually registered and route both system
        // broadcasts to the callback, rather than only filling the fields.
        val device = manager.adapter.getRemoteDevice(address)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED))
        app.sendOrderedBroadcast(Intent(BluetoothDevice.ACTION_PAIRING_REQUEST)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device), null)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, link.bonds)
        assertEquals(1, link.pairings)

        SensorBluetooth.start(true)
        assertEquals(initialReceivers, receivers(holder))
        assertEquals(roster + link, SensorBluetooth.mygatts())
        assertEquals(nativeNames.toList(), ColdActivationNatives.nativeLookups)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, link.bonds)
    }

    @Test
    @Config(application = PairingDeniedTestApplication::class)
    fun optionalPairingReceiverRejectionDoesNotBlockOrdinaryBluetooth() {
        val rejectingApp = app as PairingDeniedTestApplication
        ColdActivationNatives.active = arrayOf(nativeNames.first())
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone!!
        val roster = SensorBluetooth.mygatts()
        assertTrue(roster.single() is DexGattCallback)
        assertFalse(holder.bluetoothStarted)
        assertTrue(receivers(holder).all { it == null })
        ScanRetryOwnershipShadow.blockedSerials.add(nativeNames.first())
        val link = RecordingLink()
        SensorBluetooth.gattcallbacks.add(link)
        // The real optional registration throws; Android still accepts the
        // ordinary adapter-state and bond-state registrations.
        rejectingApp.rejectPairingRequests = true
        SensorBluetooth.start(true)
        assertEquals(1, rejectingApp.pairingRejections)
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertTrue(receivers(holder).take(2).all { it != null })
        assertNull(receivers(holder).last())
        assertEquals(roster + link, SensorBluetooth.mygatts())
        assertEquals(1, link.connects)
        assertTrue(link.startedWithRequiredReceivers)
        assertFalse(link.startedWithReceivers)

        val device = manager.adapter.getRemoteDevice(address)
        app.sendBroadcast(Intent(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            .putExtra(BluetoothDevice.EXTRA_DEVICE, device)
            .putExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_BONDED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, link.bonds)
    }

    @Test fun managedOnlyRecordsInitializeAndConnectAfterControllerStarts() {
        storeMedtrum()
        assertTrue(SensorBluetooth.syncNativeDevicesNoBluetooth())
        val holder = SensorBluetooth.blueone!!
        assertFalse(holder.bluetoothStarted)
        assertFalse(SensorBluetooth.scanActiveOrPending())
        assertTrue(receivers(holder).all { it == null })
        val link = RecordingLink()
        SensorBluetooth.gattcallbacks.add(link)
        ScanRetryOwnershipShadow.blockedSerials.add(medtrumId)
        SensorBluetooth.start(true)
        assertSame(holder, SensorBluetooth.blueone)
        assertTrue(holder.bluetoothStarted)
        assertTrue(link.startedWithReceivers)
        assertEquals(1, link.connects)
        assertSame(link, SensorBluetooth.mygatts().first())
        assertEquals(1, SensorBluetooth.mygatts().count { it is MedtrumBleManager })
        assertTrue(ColdActivationNatives.nativeLookups.isEmpty())
    }
}

/** Simulate platforms that deny just the optional PIN interception receiver. */
class PairingDeniedTestApplication : Applic() {
    var rejectPairingRequests = false
    var pairingRejections = 0

    override fun onCreate() {}

    override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter): Intent? {
        if (rejectPairingRequests && filter.hasAction(BluetoothDevice.ACTION_PAIRING_REQUEST)) {
            pairingRejections++
            throw SecurityException("synthetic pairing receiver rejection")
        }
        return super.registerReceiver(receiver, filter)
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class ColdActivationNatives {
    companion object {
        var active = emptyArray<String>()
        val nativeLookups = mutableListOf<String>()
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun activeSensors() = active
        @JvmStatic @Implementation fun getAndroid13() = false
        @JvmStatic @Implementation fun getdataptr(id: String): Long {
            nativeLookups.add(id)
            return (active.indexOf(id) + 1).toLong()
        }
        @JvmStatic @Implementation fun getLibreVersion(pointer: Long): Int = when (pointer) {
            1L -> 0x40
            2L -> 0x20
            3L -> SensorSourceResolver.SENSOR_KIND_CARESENS_AIR
            else -> 2
        }
    }
}
