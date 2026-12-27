package tk.glucodata

import android.content.Context
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.CopyOnWriteArrayList

/** Exercise production discovery; stop at the real Wear transport send boundary. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, LegacyUpgradeSenderShadow::class])
class WearLegacyUpgradeEntryTests {
    private val watch = "legacy-upgrade-watch"
    private val existing = "SIBI:LEGACYUPGRADE"
    private val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
    private var savedSender: Any? = null

    @Before fun init() {
        assumeFalse(Applic.isWearable)
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        WearDirectSetup.cancelAll()
        SensorBluetooth.gattcallbacks.clear()
        WearProtocol.resetForTest()
        LegacyUpgradeSenderShadow.sent.clear()
        // Exact public release preference shape; the upgraded watch may not
        // yet know this sensor (or may have a different current primary).
        Applic.app.getSharedPreferences("wear_routing_request", Context.MODE_PRIVATE).edit()
            .putBoolean("direct.$watch", true).putBoolean("enter.$watch", true).putString("sensor.$watch", existing).commit()
        savedSender = senderField.get(null)
        MessageSender.onCompanionEnabledChanged(true)
        senderField.set(null, MessageSender(Applic.app))
    }

    @After fun finish() {
        if (Applic.isWearable) return
        senderField.set(null, savedSender)
        WearDirectSetup.cancelAll()
        WearProtocol.resetForTest()
    }

    private fun discover(capabilities: ByteArray) {
        WearProtocol.onPeerVersionReport(capabilities, watch)
        val scope = MessageSender.scope.coroutineContext[Job]!!
        val before = scope.children.toSet()
        WearRoutingRequest.onPeerAvailable(watch, reconnected = true)
        runBlocking { withTimeout(5_000) { scope.children.filterNot { it in before }.toList().joinAll() } }
    }

    @Test fun upgradeDoesNotSendUnscopedOnWhileFullSetupIsUnavailable() {
        val legacy = WearRoutingRequest.currentLegacyIntent(watch)!!
        discover(WearProtocol.handshake())
        assertTrue("Legacy ON/modern route is not safe before setup", LegacyUpgradeSenderShadow.sent.isEmpty())
        assertNull(WearDirectSet.phoneIntent(watch))
        assertEquals(legacy, WearRoutingRequest.currentLegacyIntent(watch))
        assertEquals(setOf(existing), WearRoutingRequest.effectiveAssignedSensors(watch))
        assertTrue(WearRoutingRequest.enterRequested(watch))
    }

    @Test fun queuedLegacyOnCannotLeaveAfterModernCapabilityReport() {
        WearProtocol.onPeerVersionReport("v:1".toByteArray(), watch)
        val sender = MessageSender.getMessageSender()!!
        val legacy = WearRoutingRequest.currentLegacyIntent(watch)!!
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), watch)
        assertFalse(sender.sendLegacyDirectRoute(watch, legacy.direct))
        assertTrue(LegacyUpgradeSenderShadow.sent.isEmpty())
        // The narrow ON guard must not block a legacy safety OFF.
        assertTrue(sender.sendLegacyDirectRoute(watch, false))
        assertArrayEquals(byteArrayOf(0), LegacyUpgradeSenderShadow.sent.single())
        assertEquals(legacy, WearRoutingRequest.currentLegacyIntent(watch))
    }

    @Test fun releasedPeerStillReceivesExistingSingleByteOn() {
        val legacy = WearRoutingRequest.currentLegacyIntent(watch)!!
        discover("v:1".toByteArray())
        assertArrayEquals(byteArrayOf(1), LegacyUpgradeSenderShadow.sent.single())
        assertEquals(legacy, WearRoutingRequest.currentLegacyIntent(watch))
    }
}

@Implements(value = MessageSender::class, callThroughByDefault = true)
class LegacyUpgradeSenderShadow {
    companion object { val sent = CopyOnWriteArrayList<ByteArray>() }
    @Implementation fun nameSendMessageResult(node: String, path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
        if (path == WearMessagePath.BLUETOOTH) sent.add(data.copyOf())
        return true
    }
}
