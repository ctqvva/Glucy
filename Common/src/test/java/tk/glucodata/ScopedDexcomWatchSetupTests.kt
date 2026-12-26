package tk.glucodata

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

/** Real setup importer and callback factory; only native Dexcom record IO is synthetic. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [ScopedDexcomWatchSetupTests.NativeSetup::class])
class ScopedDexcomWatchSetupTests {
    private val source = "dexcom-test-phone"
    private val serial = "TESTDEXCOM1"
    private val parked = "TESTDEXCOM2"
    private val managed = "SIBI:OTHERDEXTEST"
    private var oldHolder: SensorBluetooth? = null

    @Before fun init() {
        assumeTrue(Applic.isWearable)
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "tk.glucodata_preferences"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        NativeSetup.created = false
        WearProtocol.resetForTest()
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), source)
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
            .putStringSet("sibionics_managed_sensors", setOf("$managed||Demo|eu|TEST||")).commit()
        SensorIdentity.invalidateCaches()
    }

    @After fun finish() {
        if (!Applic.isWearable) return
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = oldHolder
        SensorIdentity.invalidateCaches()
        WearProtocol.resetForTest()
    }

    private fun payload(): ByteArray = JSONObject().put("version", 1).put("takeover", true).put("entries", JSONArray())
        .put("dexcom", JSONObject().put("serial", serial).put("scan", "SYNTHETIC-DEMO-SCAN")
            .put("anchor", JSONArray(listOf(1_800_000_000L, 1, 2, 3, 4, 5))).put("phoneSlot", DexcomBluetoothSlot.MOBILE_APP))
        .toString().toByteArray()

    private fun verifyExactMaterialization() {
        assertTrue("native setup really applied", NativeSetup.created)
        assertFalse("a Dexcom setup must not instantiate a parked native sibling",
            SensorBluetooth.mygatts().any { SensorIdentity.matches(it.SerialNumber, parked) })
        assertFalse("a Dexcom setup must not instantiate a parked managed sibling",
            SensorBluetooth.mygatts().any { SensorIdentity.matches(it.SerialNumber, managed) })
        val driver = SensorBluetooth.mygatts().singleOrNull() as? DexGattCallback
        assertNotNull("selected Dexcom's real driver materialized", driver)
        assertEquals(serial, driver!!.SerialNumber)
        assertEquals(DexcomBluetoothSlot.SMART_WATCH, driver.authSlot)
    }

    private fun receive(epoch: Long?) {
        val ticket = WearDirectSetup.Ticket(111L, serial)
        val frame = WearDirectSetup.requestPayload(payload(), ticket, epoch)
        val receipt = WearDirectSetup.applyReceived(Applic.app, source, frame, ticket) {
            ManagedSensorHandoff.applyIncomingForDirect(Applic.app, frame, serial)
        }
        verifyExactMaterialization()
        assertEquals(true, receipt?.applied)
        if (epoch != null) assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    @Test fun scopedDirectDoesNotMaterializeUnrelatedParkedSensors() = receive(930L)

    @Test fun scopedAutoDoesNotMaterializeUnrelatedParkedSensors() = receive(null)

    @Test fun legacySiblingImportRespectsAnotherLanesOngoingPreparation() {
        assertTrue(WearDirectSet.holdWatchSetup(source, 930L, managed, alreadyLocal = false))
        val applied = ManagedSensorHandoff.applyIncoming(Applic.app, payload())
        verifyExactMaterialization()
        assertTrue(applied)
        assertTrue(WearDirectSet.watchSetupBlocksAcquisition(managed))
    }

    @Implements(value = Natives::class, callThroughByDefault = false)
    class NativeSetup {
        companion object {
            var created = false
            @JvmStatic @Implementation fun __staticInitializer__() {}
            @JvmStatic @Implementation fun getusebluetooth() = true
            @JvmStatic @Implementation fun getAndroid13() = false
            @JvmStatic @Implementation fun addDexcomScanFromPeer(scan: String, anchor: LongArray): String {
                created = true
                return "TESTDEXCOM1"
            }
            @JvmStatic @Implementation fun activeSensors() = if (created) arrayOf("TESTDEXCOM1", "TESTDEXCOM2") else arrayOf("TESTDEXCOM2")
            @JvmStatic @Implementation fun getdataptr(id: String) = when (id) {
                "TESTDEXCOM1" -> if (created) 42L else 0L
                "TESTDEXCOM2" -> 43L
                else -> 0L
            }
            @JvmStatic @Implementation fun getLibreVersion(ptr: Long) = 0x40
            @JvmStatic @Implementation fun lastsensorname() = "TESTDEXCOM1"
        }
    }
}
