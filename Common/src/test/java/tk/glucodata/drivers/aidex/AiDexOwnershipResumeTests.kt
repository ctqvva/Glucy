package tk.glucodata.drivers.aidex

import android.bluetooth.BluetoothAdapter
import android.content.Context
import android.os.Handler
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import tk.glucodata.*
import tk.glucodata.drivers.aidex.native.ble.AiDexBleManager

/** The real ownership and private BLE scanner paths in both phone and Wear.
 * No Room, glucose algorithm, or synthetic scanner lifecycle. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [NativeHistoryNames::class])
@ConscryptMode(ConscryptMode.Mode.OFF)
class AiDexOwnershipResumeTests {
    private val serial = "X-TESTHANDOFF01"
    private lateinit var driver: AiDexBleManager
    private var previousApp: Applic? = null

    @Before fun init() {
        previousApp = Applic.app
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        listOf("AiDexNativePrefs", "tk.glucodata_preferences", "wear_routing_request", "wear_direct_set").forEach {
            Applic.app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        SensorBluetooth.gattcallbacks.clear()
        driver = AiDexBleManager(serial, 0L, 4)
        SensorBluetooth.gattcallbacks.add(driver)
        SensorIdentity.invalidateCaches()
    }

    @After fun finish() {
        if (::driver.isInitialized) {
            driver.softDisconnect()
            val thread = AiDexBleManager::class.java.getDeclaredField("handlerThread").apply { isAccessible = true }
                .get(driver) as android.os.HandlerThread
            thread.quitSafely()
            SensorBluetooth.gattcallbacks.remove(driver)
        }
        SensorIdentity.invalidateCaches()
        Applic.app = previousApp
    }

    @Test fun broadcastOnlyCollectionRestartsAfterRealOwnershipReleaseAndHandback() =
        exerciseOwnershipReturn(confirmedUnpair = false)

    @Test fun confirmedUnpairBroadcastOnlyCollectionStillRestartsAfterHandback() =
        exerciseOwnershipReturn(confirmedUnpair = true)

    private fun exerciseOwnershipReturn(confirmedUnpair: Boolean) {
        val adapter = BluetoothAdapter.getDefaultAdapter()
        Shadows.shadowOf(adapter).setEnabled(true)
        val scanner = Shadows.shadowOf(adapter.bluetoothLeScanner)
        val handler = AiDexBleManager::class.java.getDeclaredField("handler").apply { isAccessible = true }
            .get(driver) as Handler
        val ownership = SensorOwnershipRuntime::class.java
        val release = ownership.getDeclaredMethod("release", String::class.java).apply { isAccessible = true }
        val resume = ownership.getDeclaredMethod("resume", String::class.java, String::class.java).apply { isAccessible = true }
        val nativePrefs = Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
        nativePrefs.edit().putInt("historyBriefNextIndex_$serial", 123).commit()
        try {
            if (confirmedUnpair) {
                val managerClass = AiDexBleManager::class.java
                // The sensor's confirmed DELETE_BOND ACK intentionally leaves
                // an unpaired private broadcast receiver (no GATT connection).
                handler.post {
                    managerClass.getDeclaredField("pendingUnpairDisconnect").apply { isAccessible = true }
                        .setBoolean(driver, true)
                    managerClass.getDeclaredMethod("handleDeleteBondResponse", ByteArray::class.java)
                        .apply { isAccessible = true }.invoke(driver, byteArrayOf(0xF2.toByte(), 0x01))
                }
            } else driver.setBroadcastOnlyConnection(true)
            Shadows.shadowOf(handler.looper).idle()
            assertEquals(confirmedUnpair, AiDexBleManager::class.java.getDeclaredField("isUnpaired")
                .apply { isAccessible = true }.getBoolean(driver))
            assertTrue(driver.broadcastOnlyConnection)
            assertEquals("private scan is active before the handoff", 1, scanner.scanCallbacks.size)
            release.invoke(SensorOwnershipRuntime, serial)
            assertTrue(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            assertTrue("release stops only the private scan", scanner.scanCallbacks.isEmpty())
            driver.connectDevice(0)
            Shadows.shadowOf(handler.looper).idle()
            assertTrue("the released lane remains silent", scanner.scanCallbacks.isEmpty())
            resume.invoke(SensorOwnershipRuntime, serial, "test ownership return")
            Shadows.shadowOf(handler.looper).idle()
            assertFalse(driver.pauseRequested())
            assertTrue("handoff must not reset broadcast-only mode", driver.broadcastOnlyConnection)
            assertEquals("resume must restart actual private scan", 1, scanner.scanCallbacks.size)
            assertEquals("preserve the existing history session", 123, nativePrefs.getInt("historyBriefNextIndex_$serial", 0))
            // A second return while Bluetooth is disabled must not consume
            // the pending private receiver restart.
            release.invoke(SensorOwnershipRuntime, serial)
            Shadows.shadowOf(adapter).setEnabled(false)
            resume.invoke(SensorOwnershipRuntime, serial, "test ownership return with disabled adapter")
            Shadows.shadowOf(handler.looper).idle()
            assertTrue(scanner.scanCallbacks.isEmpty())
            Shadows.shadowOf(adapter).setEnabled(true)
            driver.connectDevice(0)
            Shadows.shadowOf(handler.looper).idle()
            assertEquals("adapter recovery re-arms private scan", 1, scanner.scanCallbacks.size)
            if (confirmedUnpair) {
                // Delete-with-unbind suppression still fences acquisition,
                // even though the explicitly unpaired sensor can broadcast.
                release.invoke(SensorOwnershipRuntime, serial)
                driver.suppressPostUnpairBroadcastScan()
                resume.invoke(SensorOwnershipRuntime, serial, "test ownership return while deletion suppressed")
                Shadows.shadowOf(handler.looper).idle()
                assertTrue(scanner.scanCallbacks.isEmpty())
                driver.releasePostUnpairBroadcastScanSuppression()
                Shadows.shadowOf(handler.looper).idle()
                assertEquals(1, scanner.scanCallbacks.size)
            }
        } finally {
            if (SensorOwnershipRuntime.hasStoodDown(serial)) resume.invoke(SensorOwnershipRuntime, serial, "fixture cleanup")
            driver.softDisconnect()
            Shadows.shadowOf(handler.looper).idle()
        }
    }
}
