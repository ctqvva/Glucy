package tk.glucodata

import android.content.Context
import android.content.ComponentName
import android.content.pm.PackageManager
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.robolectric.shadows.ShadowSystemClock
import org.robolectric.shadow.api.Shadow
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothProfile
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ScheduledExecutorService
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Actual route receive/ACK transmission, with only the Data Layer endpoint faked. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class,
    shadows = [NativeHistoryNames::class, CooperativeReleaseGrantTests.Wire::class, CooperativeReleaseGrantTests.CompanionOn::class, SourceApplicationQuiescenceTests.Radio::class])
class CooperativeReleaseGrantTests {
    @get:Rule val testName = TestName()
    private val suffix get() = testName.methodName.hashCode().toUInt().toString(16)
    private val source get() = "cooperative-peer-$suffix"
    private val serial get() = "SIBI:COOPERATIVE$suffix"
    private val generation = 932L
    private val ownerExecutor get() = SensorOwnershipRuntime::class.java.getDeclaredField("executor").apply { isAccessible = true }
        .get(SensorOwnershipRuntime) as ScheduledExecutorService
    private fun reconcile() = SensorOwnershipRuntime::class.java.getDeclaredMethod("reconcile").apply { isAccessible = true }.invoke(SensorOwnershipRuntime)
    private fun idle() = ownerExecutor.submit {}.get(5, TimeUnit.SECONDS)
    private fun park(action: () -> Unit) {
        val entered = CountDownLatch(1); val unblock = CountDownLatch(1)
        ownerExecutor.submit { entered.countDown(); unblock.await(12, TimeUnit.SECONDS) }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        try { action() } finally { unblock.countDown() }
    }
    private fun advance(seconds: Long) = ShadowSystemClock.advanceBy(Duration.ofSeconds(seconds))
    private var oldHolder: SensorBluetooth? = null
    private class Driver(serial: String) : SuperGattCallback(serial, 1L, 0) {
        var starts = 0
        var discoveryCheck: (() -> Unit)? = null
        override fun usesBluetoothDiscovery(): Boolean { discoveryCheck?.invoke(); return true }
        override fun getReadingIntervalMinutes() = 1
        override fun connectDevice(delay: Long): Boolean { starts++; return true }
        override fun reconnect(now: Long): Boolean { starts++; return true }
        fun connected(): BluetoothGatt = Shadow.newInstanceOf(BluetoothGatt::class.java).also {
            mBluetoothGatt = it; onConnectionStateChange(it, 0, BluetoothProfile.STATE_CONNECTED)
        }
        fun accepted(sample: Long) = markLocalReadingAccepted(sample)
    }
    private class ColdDriver(serial: String) : SuperGattCallback(serial, 1L, 0) {
        fun schedule(): Boolean {
            mActiveDeviceAddress = "AA:BB:CC:DD:EE:10"
            mActiveBluetoothDevice = android.bluetooth.BluetoothAdapter.getDefaultAdapter().getRemoteDevice(mActiveDeviceAddress)
            return connectDevice(60_000L)
        }
        fun pending() = connectScheduled()
    }
    private fun driver() = Driver(serial).also { SensorBluetooth.gattcallbacks.add(it) }
    private val senderField = MessageSender::class.java.getDeclaredField("messagesender").apply { isAccessible = true }
    private var oldSender: Any? = null

    @Implements(value = GoogleServices::class, callThroughByDefault = true)
    class CompanionOn {
        companion object { @JvmStatic @Implementation fun isPlayServicesAvailable(context: Context?) = true }
    }

    @Implements(value = MessageSender::class, callThroughByDefault = true)
    class Wire {
        companion object {
            val sent = LinkedBlockingQueue<Triple<String, WearMessagePath, ByteArray>>()
            @Volatile var transportSucceeds = true
            @Volatile var acceptScopedSetup = false
        }
        @Implementation fun nameSendMessageResult(name: String, path: WearMessagePath, data: ByteArray, timeoutSeconds: Long): Boolean {
            sent.add(Triple(name, path, data.copyOf()))
            if (acceptScopedSetup && path == WearMessagePath.SENSOR_HANDOFF) {
                val request = JSONObject(data.toString(Charsets.UTF_8)).optJSONObject("directSetupRequest")
                if (request != null) WearDirectSetup.acceptReceipt(name, WearDirectSetup.Receipt(
                    WearDirectSetup.Ticket(request.getLong("generation"), request.getString("sensor")), true))
            }
            return transportSucceeds
        }
    }

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        for (name in listOf("wear_direct_set", "wear_direct_setup", "wear_routing_request", "tk.glucodata_preferences"))
            Applic.app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
        WearProtocol.resetForTest()
        Wire.sent.clear(); Wire.transportSucceeds = true; Wire.acceptScopedSetup = false
        oldHolder = SensorBluetooth.blueone
        SensorBluetooth.gattcallbacks.clear()
        SensorBluetooth.blueone = SensorBluetooth().apply { bluetoothStarted = true }
        SensorIdentity.invalidateCaches()
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        oldSender = senderField.get(null)
        senderField.set(null, MessageSender(Applic.app))
        if (!Applic.isWearable) {
            Applic.app.packageManager.setComponentEnabledSetting(ComponentName(Applic.app, "tk.glucodata.MessageReceiver"),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED, PackageManager.DONT_KILL_APP)
            MessageSender.onCompanionEnabledChanged(true)
        }
        idle()
    }

    @After fun finish() {
        NativeHistoryNames.fullNames.remove(serial)
        SensorIdentity.invalidateCaches()
        idle()
        park {
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            releases.resume(serial)
            SensorBluetooth.gattcallbacks.clear()
            SensorBluetooth.blueone = oldHolder
            SensorIdentity.invalidateCaches()
            senderField.set(null, oldSender)
            WearProtocol.resetForTest()
            Wire.sent.clear()
        }
    }

    private fun negotiate(common: Boolean = true) = WearProtocol.onPeerVersionReport(
        ("v:1\n${WearDirectSet.CAPABILITY}" + if (common) "\ncooperative-release-1" else "").toByteArray(), source)
    private fun route(gen: Long = generation, cooperative: Boolean = true) = WearDirectSet.Snapshot(gen, true, mapOf(serial to gen), cooperative)
    private fun prepareFrame() = WearDirectSet.encode(route())
    private fun grantFrame(token: String, snapshot: WearDirectSet.Snapshot = route(), extended: Boolean = false,
        committed: Map<String, Long> = emptyMap()) =
        WearDirectSet.encode(snapshot, grant = WearDirectSet.ReleaseGrant(token, 1000L,
            snapshot.lanes.keys.associateWith { 180_000L }, if (extended) snapshot.lanes.keys else emptySet(), committed))
    private fun beginWatch(snapshot: WearDirectSet.Snapshot = route()): String {
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(snapshot)))
        val reply = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) {
            it.optString("kind") == "ack" && it.optJSONObject("route")?.optLong("generation") == snapshot.generation && it.has("ready")
        }
        return reply.getString("ready")
    }
    private fun waitForFrame(wanted: WearMessagePath, predicate: (JSONObject) -> Boolean = { true }): JSONObject {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < end) {
            val (node, path, data) = Wire.sent.poll(500, TimeUnit.MILLISECONDS) ?: continue
            if (node == source && path == wanted && data.size >= 3 && data[1] == '{'.code.toByte()) {
                val body = JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8))
                if (predicate(body)) return body
            }
        }
        error("actual $wanted frame not sent")
    }
    private fun waitForReply() = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS)
    private fun noGrantSent() = Wire.sent.none { (node, path, data) -> node == source && path == WearMessagePath.BLUETOOTH &&
        data.size >= 3 && data[1] == '{'.code.toByte() && JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).has("releaseGrant") }

    @Test fun nativeQueuedOnCannotSupersedeDurableModernOff() {
        if (Applic.isWearable) return
        WearProtocol.onPeerVersionReport(("v:1\n${WearDirectSet.CAPABILITY}\n${WearDirectSetup.CAPABILITY}\ncooperative-release-1").toByteArray(), source)
        park {
            driver()
            phoneRoute()
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val off = WearDirectSet.phoneIntent(source)!!.snapshot
            assertFalse(off.enabled)
            Wire.acceptScopedSetup = true
            assertTrue("consume a stale native command so its transport queue can retire", Applic.switchbluetooth(source, byteArrayOf(1), true))
            assertEquals("unversioned JNI command must not create another generation", off, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertFalse(WearRoutingRequest.directRequested(source))
        }
    }

    @Test fun nativeQueuedOnAfterKnownDowngradeCannotEraseModernOffButOldPeerStillWorks() {
        if (Applic.isWearable) return
        negotiate()
        park {
            driver()
            phoneRoute()
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val oldReport = ("v:1\n${WearRouteProtocol.CAPABILITY}").toByteArray()
            WearProtocol.onPeerVersionReport(oldReport, source)
            WearRoutingRequest.onPeerAvailable(source, reconnected = true)
            assertNull("older transport legitimately drops the modern route record", WearDirectSet.phoneIntent(source))
            assertFalse(WearRoutingRequest.directRequested(source))
            assertTrue(Applic.switchbluetooth(source, byteArrayOf(1), true))
            assertFalse("downgrade must preserve the modern OFF authority", WearRoutingRequest.directRequested(source))
            val genuinelyLegacy = "legacy-native-$suffix"
            WearProtocol.onPeerVersionReport(oldReport, genuinelyLegacy)
            assertTrue("old peer's actual native setup/route remains supported", Applic.switchbluetooth(genuinelyLegacy, byteArrayOf(1), true))
            assertTrue(WearRoutingRequest.directRequested(genuinelyLegacy))
            assertNotNull(WearRoutingRequest.currentCommand(genuinelyLegacy))
        }
    }

    @Test fun staleLegacyOnCannotClearWatchModernOffDuringCapabilityDowngrade() {
        if (!Applic.isWearable) return
        val oldReport = ("v:1\n${WearRouteProtocol.CAPABILITY}").toByteArray()
        WearProtocol.onPeerVersionReport(oldReport, source)
        val claim = Applic.app.getSharedPreferences("wear_sensor_claim", Context.MODE_PRIVATE)
        claim.edit().clear().commit()
        val legacy = WearRouteProtocol.Command(generation - 10L, true, serial)
        assertEquals(true, WearSensorClaim.onRouteMessage(source, WearRouteProtocol.encode(legacy)))
        assertTrue(WearSensorClaim.isDirectRequested())
        negotiate()
        val off = WearDirectSet.Snapshot(generation, false, emptyMap())
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
        assertFalse(WearSensorClaim.isDirectRequested())
        WearProtocol.onPeerVersionReport(oldReport, source)
        WearSensorClaim.onRouteMessage(source, WearRouteProtocol.encode(legacy))
        assertFalse("old legacy ON cannot resurrect a canceled modern route", WearSensorClaim.isDirectRequested())
        assertEquals(off, WearDirectSet.watchSnapshot())
        val intentional = WearRouteProtocol.Command(generation + 1L, true, serial)
        assertEquals(true, WearSensorClaim.onRouteMessage(source, WearRouteProtocol.encode(intentional)))
        assertTrue("a genuinely newer versioned legacy command remains eligible", WearSensorClaim.isDirectRequested())
    }

    @Test fun managedImportOnArmedWatchCannotAcquireBeforeReleaseGrantEvenWithoutAnyPhoneProof() {
        if (!Applic.isWearable) return
        val context = Applic.app
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), source)
        val prefs = context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val epoch = generation - 1
        val ticket = WearDirectSetup.Ticket(111, serial)
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf("$serial||Demo|eu|TEST||")).commit()
        val payload = ManagedSensorHandoff.forSelectedSensor(context, serial)
        val other = "SIBI:UNRELATED"
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf("$other||Demo|eu|TEST||")).commit()
        val request = JSONObject(WearDirectSetup.requestPayload(payload, ticket).toString(Charsets.UTF_8))
        request.getJSONObject("directSetupRequest").put("prepareEpoch", epoch)
        val wire = request.toString().toByteArray()
        var blockedBeforeMaterializing = false
        val result = WearDirectSetup.applyReceived(context, source, wire, ticket) {
            blockedBeforeMaterializing = SensorOwnershipRuntime.blocksLocalConnection(serial)
            // Applying native setup may teach the watch the full alias as its
            // caches are rebuilt. The materialized driver's spelling must not
            // create a gap between preflight and its first physical gate.
            NativeHistoryNames.fullNames[serial] = "FULLIMPORT$suffix"
            SensorIdentity.invalidateCaches()
            ManagedSensorHandoff.applyIncomingForDirect(context, wire, serial)
        }
        assertEquals(true, result?.applied)
        assertTrue("the receiver holds a real callback, not just a history row",
            SensorBluetooth.mygatts().any { SensorIdentity.matches(it.SerialNumber, serial) })
        assertFalse("a scoped import may not materialize an unrelated parked driver",
            SensorBluetooth.mygatts().any { SensorIdentity.matches(it.SerialNumber, other) })
        assertTrue("the physical connect gate must already be closed inside apply, before callbacks are created", blockedBeforeMaterializing)
        val cold = ColdDriver("FULLIMPORT$suffix")
        assertFalse(cold.schedule()); assertFalse(cold.pending())
        NativeHistoryNames.fullNames.remove(serial)
        SensorIdentity.invalidateCaches()
        assertFalse(SensorOwnershipRuntime.blocksLocalConnection("SIBI:UNRELATED"))
        val token = beginWatch()
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        idle() // allow the real queued grant reconciliation to resume this staged callback
        assertTrue("the granted lane is now selected", WearDirectSet.watchPrefers(serial) == true)
        assertFalse("the pre-import fence must be superseded", WearDirectSet.watchSetupBlocksAcquisition(serial))
        assertFalse("the physical acquisition gate must reopen after arbitration", SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    @Test fun obsoleteOrForeignPreparationDoesNotRunImportsOrFenceUnrelatedLanes() {
        if (!Applic.isWearable) return
        val context = Applic.app
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), source)
        val sibling = "SIBI:OTHERFENCETEST"
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().putStringSet(
            "sibionics_managed_sensors", setOf("$serial||Demo|eu|TEST||", "$sibling||Demo|eu|TEST||")).commit()
        fun apply(node: String, gen: Long, epoch: Long?, id: String, represented: String = id, callback: () -> Boolean): Boolean {
            val ticket = WearDirectSetup.Ticket(gen, id)
            val payload = WearDirectSetup.requestPayload(ManagedSensorHandoff.forSelectedSensor(context, represented), ticket, epoch)
            return WearDirectSetup.applyReceived(context, node, payload, ticket, apply = callback)?.applied == true
        }
        assertFalse(apply("wrong-payload", 1, generation - 1, sibling, serial) { fail("cross-lane import"); true })
        assertFalse(WearDirectSet.watchSetupBlocksAcquisition(sibling))
        assertTrue(apply(source, 1, generation - 1, serial) { SensorOwnershipRuntime.blocksLocalConnection(serial) })
        assertFalse(apply("another-source", 2, generation, serial) { fail("foreign import replaced pending fence"); true })
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "another-source")
        assertFalse(apply("another-source", 3, null, serial) { fail("foreign epochless import mutated staged setup"); true })
        assertFalse(apply(source, 2, null, serial) { fail("delayed same-phone Auto mutated staged setup"); true })
        assertTrue(apply(source, 2, null, sibling) { !SensorOwnershipRuntime.blocksLocalConnection(sibling) })
        assertFalse("legacy raw import of the staged lane must also be refused",
            ManagedSensorHandoff.applyIncoming(context, ManagedSensorHandoff.forSelectedSensor(context, serial)))
        assertTrue("a separately scoped raw sibling is not blanket-blocked",
            ManagedSensorHandoff.applyIncoming(context, ManagedSensorHandoff.forSelectedSensor(context, sibling)))
        advance(211)
        assertTrue("expiry by itself must never authorize the staged collector", WearDirectSet.watchSetupBlocksAcquisition(serial))
        assertFalse("a genuinely absent Auto source can recover normally after abandonment",
            WearDirectSet.watchSetupBlocksAcquisition(serial) { true })
        val off = WearDirectSet.Snapshot(generation, false, emptyMap())
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
        assertFalse(WearDirectSet.watchSetupBlocksAcquisition(serial))
        assertFalse(apply(source, 3, generation - 1, serial) { fail("stale epoch imported after OFF"); true })
        assertFalse(WearDirectSet.watchSetupBlocksAcquisition(sibling))
    }

    @Test fun actualPhoneSetupMarksOnlyCooperativeDirectAndDoesNotImportIntoUnfencedDraftPeer() {
        if (Applic.isWearable) return
        val sender = MessageSender.getMessageSender()!!
        Wire.acceptScopedSetup = true
        val payload = JSONObject().put("version", 1).put("takeover", true).toString().toByteArray()
        fun run(epoch: Long?): Pair<Boolean, JSONObject?> {
            val req = WearDirectSetup.begin(source, serial, epoch)!!
            Wire.sent.clear()
            return try {
                val ok = WearDirectSetup.awaitApplication(sender, req, payload, allowNativeLegacy = false)
                val entry = Wire.sent.firstOrNull { it.second == WearMessagePath.SENSOR_HANDOFF }?.third
                    ?.let { JSONObject(it.toString(Charsets.UTF_8)).getJSONObject("directSetupRequest") }
                ok to entry
            } finally { WearDirectSetup.finish(req) }
        }
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), source)
        val modern = run(generation)
        assertTrue(modern.first)
        assertEquals(generation, modern.second!!.getLong("prepareEpoch"))
        assertFalse(run(null).second!!.has("prepareEpoch"))
        WearProtocol.onPeerVersionReport(("v:1\n" + WearDirectSetup.CAPABILITY + "\ncooperative-release-1").toByteArray(), source)
        val draft = run(generation)
        assertFalse(draft.first); assertNull("receiver cannot fence materialization", draft.second)
        WearProtocol.onPeerVersionReport(("v:1\n" + WearDirectSetup.CAPABILITY).toByteArray(), source)
        val legacy = run(generation)
        assertTrue(legacy.first); assertFalse(legacy.second!!.has("prepareEpoch"))
    }

    @Test fun pendingSetupSurvivesAliasResolutionAndRefusesOlderRouteOrLegacyReplay() {
        if (!Applic.isWearable) return
        val short = "IMPORTALIAS$suffix"
        val full = "FULLIMPORT$suffix"
        val epoch = generation - 1
        assertTrue(WearDirectSet.holdWatchSetup(source, epoch, short, alreadyLocal = false))
        try {
            NativeHistoryNames.fullNames[short] = full
            SensorIdentity.invalidateCaches()
            assertTrue(WearDirectSet.watchSetupBlocksAcquisition(full))
            assertTrue(WearDirectSet.watchSetupStillHeld(source, epoch, short, alreadyLocal = false))
            assertFalse(WearDirectSet.watchApply(source, WearDirectSet.encode(route(epoch - 1))))
            WearProtocol.onPeerVersionReport("v:1".toByteArray(), source)
            assertNull(WearSensorClaim.onRouteMessage(source, byteArrayOf(1)))
            assertTrue(WearDirectSet.watchSetupBlocksAcquisition(full))
            val off = WearDirectSet.Snapshot(generation, false, emptyMap())
            assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
            assertFalse(WearDirectSet.watchSetupBlocksAcquisition(full))
        } finally { NativeHistoryNames.fullNames.remove(short); SensorIdentity.invalidateCaches() }
    }

    @Test fun legacyReceiverPacketCannotOvertakeEarlierQueuedReservation() {
        if (!Applic.isWearable) return
        val prefs = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
        val roster = "sibionics_managed_sensors"
        prefs.edit().putStringSet(roster, setOf("$serial||Demo|eu|TEST||")).commit()
        val payload = ManagedSensorHandoff.forSelectedSensor(Applic.app, serial)
        prefs.edit().remove(roster).commit()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val drained = CountDownLatch(1)
        val held = java.util.concurrent.atomic.AtomicBoolean(false)
        MessageReceiver.runNativeOp("queued prepare") {
            entered.countDown()
            if (release.await(10, TimeUnit.SECONDS))
                held.set(WearDirectSet.holdWatchSetup(source, generation, serial, alreadyLocal = false))
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val event = object : com.google.android.gms.wearable.MessageEvent {
                override fun getRequestId() = 1
                override fun getSourceNodeId() = source
                override fun getPath() = WearMessagePath.SENSOR_HANDOFF.wire
                override fun getData() = payload
            }
            MessageReceiver().onMessageReceived(event)
            assertFalse("legacy receiver must not apply ahead of an earlier queued prepare", prefs.contains(roster))
        } finally {
            release.countDown()
            MessageReceiver.runNativeOp("drain legacy receive") { drained.countDown() }
            assertTrue(drained.await(5, TimeUnit.SECONDS))
        }
        assertTrue(held.get())
        assertFalse("after serialization the matching reservation rejects the old packet", prefs.contains(roster))
    }

    @Test fun epochlessImportMustReestablishAsymmetricNegotiationAndRespectPreparedRoute() {
        if (!Applic.isWearable) return
        val ticket = WearDirectSetup.Ticket(108L, serial)
        val wire = WearDirectSetup.requestPayload(JSONObject().toString().toByteArray(), ticket)
        var applied = 0
        fun receive() = WearDirectSetup.applyReceived(Applic.app, source, wire, ticket) { applied++; true }
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), source)
        WearProtocol.invalidateCooperativeReleaseCapability(source) // only receiver lost its discovery state
        assertNull(receive())
        assertEquals(0, applied)
        WearProtocol.onPeerVersionReport(("v:1\n" + WearDirectSetup.CAPABILITY + "\ncooperative-release-1").toByteArray(), source)
        assertEquals(false, receive()?.applied); assertEquals(0, applied)
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), source)
        // The preliminary stamp is retired after PREPARE, but the awaiting
        // route must continue protecting its exact lane until OFF.
        beginWatch()
        assertEquals(false, receive()?.applied); assertEquals(0, applied)
        val off = WearDirectSet.Snapshot(generation + 1, false, emptyMap())
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
        // None of these negative/unknown observations consumed the ticket.
        assertEquals(true, receive()?.applied); assertEquals(1, applied)
    }

    @Test fun deliveredReadyTransportCannotActivateTargetBeforeSourceApplicationGrant() {
        if (!Applic.isWearable) return
        // The sender receives a successful transport result, but the phone
        // application never receives/commits READY (its executor is absent).
        negotiate()
        assertTrue(WearDirectSet.watchApply(source, prepareFrame()))
        assertEquals("ack", waitForReply().getString("kind"))
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < end && WearDirectSet.watchPrefers(serial) != true) Thread.sleep(25)
        assertFalse("successful READY transport delivery is not source release confirmation", WearDirectSet.watchPrefers(serial) == true)
        assertNull("no acquisition proof before the matching source grant", WearDirectSet.readingProof(serial, 100, 101))
    }
    @Test fun exactGrantActivatesOnceAndInitialAuthorityExpiresEvenWithoutOff() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        assertFalse(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        assertFalse(WearDirectSet.watchApply(source, grantFrame("wrong-token")))
        assertFalse(WearDirectSet.watchApply("other-phone", grantFrame(token)))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
        val start = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).getLong("watch.startElapsed", -1L)
        advance(60)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        assertEquals(start, Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).getLong("watch.startElapsed", -1L))
        advance(121)
        assertFalse("unproved target must stop even if phone's OFF never arrives", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, extended = true)))
        assertFalse("expired local authority cannot be reopened by late extension", WearDirectSet.watchPrefers(serial) == true)
        assertNull(WearDirectSet.readingProof(serial, 100, 101))
    }

    @Test fun lostGrantCannotActivateAfterReadyTtlEvenIfPrepareRepeatedOrOffLost() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        advance(31)
        assertTrue(WearDirectSet.watchApply(source, prepareFrame()))
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        assertFalse(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    @Test fun staleGrantAndPendingWatchRebootNeverReauthorizeNewRoute() {
        if (!Applic.isWearable) return
        negotiate()
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 7)
        val token = beginWatch()
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 8)
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        val off = WearDirectSet.Snapshot(generation + 1, false, emptyMap())
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        val next = route(generation + 2)
        val nextToken = beginWatch(next)
        assertNotEquals(token, nextToken)
        assertFalse(WearDirectSet.watchApply(source, grantFrame(token, next)))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(nextToken, next)))
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
    }

    @Test fun localProofWithoutSourceCommitRemainsBoundedEvenAfterTransportSuccess() {
        if (!Applic.isWearable) return
        negotiate()
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 11)
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        val cb = driver()
        val gatt = cb.connected()
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        val now = System.currentTimeMillis()
        assertTrue(SensorOwnershipRuntime.noteLocalReading(serial, now))
        val proof = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "proof" }
        assertEquals(generation, proof.getLong("generation"))
        advance(400)
        assertFalse("success at transport layer without source commit cannot extend authority", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, committed = mapOf(serial to now))))
        assertFalse("late commit echo cannot reauthorize an expired acquisition", WearDirectSet.watchPrefers(serial) == true)
        // A source that already committed this reading no longer monitors
        // initial acquisition. Persist the exact failed route even if discovery
        // no longer sees the phone when the delayed frame reaches this process.
        val pending = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        assertTrue(pending.getStringSet("returns.$source", emptySet()).orEmpty().contains("$serial|$generation"))
        // Let the offline send loop retire before reconnecting.
        val retries = WearDirectSet::class.java.getDeclaredField("returnRetries").apply { isAccessible = true }
            .get(WearDirectSet) as Set<*>
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (source in retries && System.nanoTime() < limit) Thread.sleep(10)
        assertFalse(source in retries)
        MessageSender.getMessageSender()!!.nodes = setOf(object : com.google.android.gms.wearable.Node {
            override fun getId() = source
            override fun getDisplayName() = "synthetic peer"
            override fun isNearby() = true
        })
        park {
            reconcile()
            assertTrue(cb.pauseRequested())
            cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            reconcile()
        }
        WearDirectSet.onPeerAvailable(source)
        val expired = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "return" }
        assertEquals(generation, expired.getLong("token"))
        assertEquals(serial, expired.getString("sensor"))
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 12)
        assertFalse(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    private fun discoverSource() {
        MessageSender.getMessageSender()!!.nodes = setOf(object : com.google.android.gms.wearable.Node {
            override fun getId() = source
            override fun getDisplayName() = "synthetic peer"
            override fun isNearby() = true
        })
    }

    @Test fun automaticGlobalReturnQuiescesConfirmedSiblingBeforeSendAndStaysClosedIfOffLost() {
        if (!Applic.isWearable) return
        negotiate()
        val sibling = "ICAN:RETURN$suffix"
        val pair = WearDirectSet.Snapshot(generation, true, linkedMapOf(serial to generation, sibling to generation), true)
        val token = beginWatch(pair)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, snapshot = pair)))
        val failed = driver()
        val steady = Driver(sibling).also { SensorBluetooth.gattcallbacks.add(it) }
        val failedGatt = failed.connected()
        val steadyGatt = steady.connected()
        val sample = System.currentTimeMillis()
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        failed.accepted(sample); steady.accepted(sample)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, snapshot = pair, committed = mapOf(sibling to sample))))
        advance(400)
        assertFalse(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(WearDirectSet.watchPrefers(sibling) == true)
        // The peer is unavailable: queue the failure, but keep the functioning
        // sibling collecting until there is actually a Return to process.
        WearDirectSet.onPeerAvailable(source)
        assertTrue(WearDirectSet.watchPrefers(sibling) == true)
        park {
            discoverSource()
            WearDirectSet.onPeerAvailable(source)
            fun returned() = Wire.sent.any { (node, path, data) ->
                node == source && path == WearMessagePath.SENSOR_CLAIM_STATUS && data.size >= 3 &&
                    data[1] == '{'.code.toByte() && JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).optString("kind") == "return"
            }
            reconcile()
            assertTrue(failed.pauseRequested())
            assertFalse("a working sibling must not be stopped just to clean up Direct", steady.pauseRequested())
            assertFalse(SensorOwnershipRuntime.blocksLocalConnection(sibling))
            failed.onConnectionStateChange(failedGatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            reconcile()
            assertTrue(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            assertFalse(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(sibling))
            Thread.sleep(250)
            assertFalse("one exact release is not a global release", returned())

            // If ordinary application arbitration has already stood down the
            // other current callback, a genuine full-set Return is possible.
            // Use the real release transition and actual terminal callback,
            // not a fabricated ownership word or a bare disconnect request.
            val release = SensorOwnershipRuntime::class.java.getDeclaredMethod("release", String::class.java).apply { isAccessible = true }
            release.invoke(SensorOwnershipRuntime, sibling)
            steady.onConnectionStateChange(steadyGatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(sibling))
            WearDirectSet.retryExpiredWatchAcquisition()
            val ret = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "return" }
            assertEquals(generation, ret.getLong("token"))
            assertEquals(serial, ret.getString("sensor"))
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(sibling))
            // The phone consumes the Return, but the OFF reply and discovery
            // both disappear. Even Auto peer-loss may not reopen this old set.
            MessageSender.getMessageSender()!!.nodes = emptySet()
            Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit()
                .putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
            val missing = SensorOwnershipRuntime::class.java.getDeclaredField("peerUndiscoverableSince").apply { isAccessible = true }
            val oldMissing = missing.getLong(SensorOwnershipRuntime)
            try {
                missing.setLong(SensorOwnershipRuntime, System.currentTimeMillis() - 31_000L)
                advance(400)
                reconcile()
                assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
                assertTrue(SensorOwnershipRuntime.blocksLocalConnection(sibling))
                assertFalse(WearDirectSet.watchPrefers(sibling) == true)
                assertTrue(WearDirectSet.watchApply(source, grantFrame(token, snapshot = pair, committed = mapOf(serial to sample, sibling to sample))))
                assertFalse("late old commit cannot reopen a stopped generation", WearDirectSet.watchPrefers(sibling) == true)
                // A replacement may materialize while an old callback's
                // terminal evidence is invalidated. Keep both in the exact
                // cohort, rather than laundering the old transport by removal.
                steady.onConnectionStateChange(steadyGatt, 0, BluetoothProfile.STATE_CONNECTED)
                val rebuilt = Driver(sibling).also { SensorBluetooth.gattcallbacks.add(it) }
                val rebuiltGatt = rebuilt.connected()
                reconcile()
                assertTrue(rebuilt.pauseRequested())
                rebuilt.onConnectionStateChange(rebuiltGatt, 0, BluetoothProfile.STATE_DISCONNECTED)
                assertFalse(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(sibling))
                steady.onConnectionStateChange(steadyGatt, 0, BluetoothProfile.STATE_DISCONNECTED)
                assertTrue(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(sibling))

                // A cold runtime must still read the durable fence before
                // rebuilding its in-memory release cohort.
                val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState").apply { isAccessible = true }
                    .get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
                releases.resume(serial); releases.resume(sibling)
                assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
                assertTrue(SensorOwnershipRuntime.blocksLocalConnection(sibling))
                reconcile()
            } finally { missing.setLong(SensorOwnershipRuntime, oldMissing) }

            // A strictly newer authenticated route is a new transaction, not
            // a revival of the old grant. Its ACK/grant can authorize again.
            val next = WearDirectSet.Snapshot(generation + 2, true, pair.lanes.keys.associateWith { generation + 2 }, true)
            val nextToken = beginWatch(next)
            assertTrue(WearDirectSet.watchApply(source, grantFrame(nextToken, snapshot = next)))
            assertTrue(WearDirectSet.watchPrefers(sibling) == true)
            reconcile()
            assertFalse("a genuinely newer grant clears the old fence", SensorOwnershipRuntime.blocksLocalConnection(serial))
            assertFalse(SensorOwnershipRuntime.blocksLocalConnection(sibling))
            assertTrue(Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
                .getStringSet("returns.$source", emptySet()).orEmpty().isEmpty())
        }
    }

    @Test fun missingOrReplacedExpiredCallbackDoesNotStopWorkingSiblingForAutomaticReturn() {
        if (!Applic.isWearable) return
        negotiate()
        val sibling = "ICAN:MISSING$suffix"
        val pair = WearDirectSet.Snapshot(generation, true, linkedMapOf(serial to generation, sibling to generation), true)
        val token = beginWatch(pair)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, snapshot = pair)))
        val failed = driver()
        failed.connected()
        val steady = Driver(sibling).also { SensorBluetooth.gattcallbacks.add(it); it.connected() }
        val sample = System.currentTimeMillis()
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        failed.accepted(sample); steady.accepted(sample)
        // The source could already have accepted both proofs.
        val proofs = mutableSetOf<String>()
        repeat(2) {
            proofs += waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) {
                it.optString("kind") == "proof" && it.optString("sensor") !in proofs
            }.getString("sensor")
        }
        assertEquals(pair.lanes.keys, proofs)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, snapshot = pair, committed = mapOf(sibling to sample))))
        // Roster loss without any exact terminal callback is not proof.
        SensorBluetooth.gattcallbacks.remove(failed)
        advance(400)
        discoverSource()
        WearDirectSet.onPeerAvailable(source)
        park {
            fun assertWorking() {
                Thread.sleep(200)
                assertTrue(WearDirectSet.watchPrefers(sibling) == true)
                assertFalse(SensorOwnershipRuntime.blocksLocalConnection(sibling))
                assertTrue(steady.hasLocallyConnectedGatt())
                assertFalse(Wire.sent.any { (node, path, data) ->
                    node == source && path == WearMessagePath.SENSOR_CLAIM_STATUS && data.size >= 3 &&
                        data[1] == '{'.code.toByte() && JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).optString("kind") == "return"
                })
            }
            reconcile()
            assertWorking()
            val rebuilt = driver().also { it.connected() }
            reconcile()
            assertNull(SensorOwnershipRuntime.captureQuiescedSourceSet(pair.lanes.keys))
            assertWorking()
            // The person's explicit Return still uses its existing path; do
            // not turn a queued automatic failure into a hidden manual gate.
            assertTrue(WearDirectSet.returnWatch(sibling))
            WearDirectSet.retryExpiredWatchAcquisition()
            val ret = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "return" }
            assertEquals(generation, ret.getLong("token"))
            assertTrue(WearDirectSet.watchPrefers(sibling) == true)
            assertTrue(rebuilt.SerialNumber == serial)
        }
    }

    @Test fun explicitUserReturnRetainsExistingWirePath() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        val cb = driver().also { it.connected() }
        discoverSource()
        assertTrue(WearDirectSet.returnWatch(serial))
        val ret = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "return" }
        assertEquals(generation, ret.getLong("token"))
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
        assertTrue(cb.hasLocallyConnectedGatt())
    }

    @Test fun exactSourceCommitEchoMakesOnlyThatLocalProofSteady() {
        if (!Applic.isWearable) return
        negotiate()
        val settings = Applic.app.contentResolver
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 11)
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        driver().also { it.connected() }
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        val now = System.currentTimeMillis()
        assertTrue(SensorOwnershipRuntime.noteLocalReading(serial, now))
        waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "proof" }
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, committed = mapOf(serial to now + 1))))
        val shared = Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE)
        assertFalse(shared.getStringSet("watch.localProved", emptySet())!!.contains(serial))
        assertFalse(WearDirectSet.watchApply(source, grantFrame("stale", committed = mapOf(serial to now))))
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, committed = mapOf(serial to now))))
        assertTrue(shared.getStringSet("watch.localProved", emptySet())!!.contains(serial))
        advance(400)
        assertTrue("source-confirmed accepted proof is steady", WearDirectSet.watchPrefers(serial) == true)
        android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 12)
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
    }

    @Test fun preexistingOwnerPrepareProtectionExpiresWithoutGrant() {
        if (!Applic.isWearable) return
        negotiate()
        val context = Applic.app
        context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        park {
            driver().also { it.connected() }
            assertTrue(SensorOwnershipRuntime.noteLocalReading(serial, System.currentTimeMillis()))
            beginWatch()
            assertTrue(WearDirectSet.watchPendingLocalOwner(serial))
            context.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().putBoolean(AutoSensorSwitch.PREF_KEY, false).commit()
            advance(31)
            assertFalse(WearDirectSet.watchPendingLocalOwner(serial))
            assertFalse(WearDirectSet.watchPrefers(serial) == true)
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        }
    }

    /** Diagnostic for #1305, not a proposed change to ordinary OFF semantics:
     * after initial deadline, a steady sibling cannot be certified by the
     * existing initial-grant revocation fence. A retry-specific reservation
     * and quiescence receipt therefore need a new protocol contract. */
    @Test fun expiredInitialGrantCannotCertifySteadySiblingForFreshGenerationRetry() {
        if (!Applic.isWearable) return
        negotiate()
        val sibling = "ICAN:STEADY$suffix"
        val pair = WearDirectSet.Snapshot(generation, true, mapOf(serial to generation, sibling to generation), true)
        val token = beginWatch(pair)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, snapshot = pair)))
        val cb = Driver(sibling).also { SensorBluetooth.gattcallbacks.add(it); it.connected() }
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        val sample = System.currentTimeMillis()
        cb.accepted(sample)
        waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) {
            it.optString("kind") == "proof" && it.optString("sensor") == sibling
        }
        // The slow lane's source echo was lost; only its sibling's commit
        // arrived while the original grant was still authorized.
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, snapshot = pair, committed = mapOf(sibling to sample))))
        advance(400)
        assertTrue("steady proven sibling has authority beyond original grant", WearDirectSet.watchPrefers(sibling) == true)
        assertFalse("failed sibling does not", WearDirectSet.watchPrefers(serial) == true)
        park {
            val off = WearDirectSet.Snapshot(generation + 1, false, emptyMap())
            assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
            assertTrue("the normal OFF is not application release of a connected sibling", cb.hasLocallyConnectedGatt())
            assertNull("the current revocation fence is already expired for the steady lane",
                WearDirectSet.watchRevocationDeadline(sibling))
            assertFalse("no actual application quiescence has been established",
                SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(sibling))
            // Any new retry must separately reserve this lane and get a new
            // application-quiescence ACK before it can count the OFF as ready.
        }
    }

    @Test fun offReceiptRequiresExactWatchTransportQuiescence() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        park {
            val cb = driver()
            val gatt = cb.connected()
            val off = WearDirectSet.Snapshot(generation + 1, false, emptyMap())
            assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(off)))
            waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "ack" && it.optJSONObject("route")?.optLong("generation") == off.generation }
            reconcile()
            assertTrue(cb.pauseRequested())
            assertFalse(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            assertTrue(Wire.sent.none { (_, path, data) -> path == WearMessagePath.SENSOR_CLAIM_STATUS &&
                data.size > 2 && data[1] == '{'.code.toByte() && JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8)).optString("kind") == "revoked" })
            cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            reconcile()
            val reply = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "revoked" }
            assertEquals(generation, reply.getLong("generation"))
            assertEquals(token, reply.getString("ready"))
            assertEquals(serial, reply.getString("sensor"))
            assertEquals(off.generation, reply.getLong("off"))
            assertFalse(WearDirectSet.watchApply(source, grantFrame(token)))
        }
    }

    @Test fun reachablePendingGrantBlocksAutoButActualPeerLossKeepsAutonomousPolicy() {
        if (!Applic.isWearable) return
        negotiate()
        Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE).edit().putBoolean(AutoSensorSwitch.PREF_KEY, true).commit()
        beginWatch()
        val sender = MessageSender.getMessageSender()!!
        sender.nodes = setOf(object : com.google.android.gms.wearable.Node {
            override fun getId() = source
            override fun getDisplayName() = "synthetic peer"
            override fun isNearby() = true
        })
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
        sender.nodes = emptySet()
        val since = SensorOwnershipRuntime::class.java.getDeclaredField("peerUndiscoverableSince").apply { isAccessible = true }
        val old = since.getLong(SensorOwnershipRuntime)
        try {
            since.setLong(SensorOwnershipRuntime, System.currentTimeMillis() - 31_000L)
            assertFalse("actual peer loss leaves ordinary Auto acquisition available", SensorOwnershipRuntime.blocksLocalConnection(serial))
            assertFalse("Auto does not activate the ungranted explicit generation", WearDirectSet.watchPrefers(serial) == true)
        } finally { since.setLong(SensorOwnershipRuntime, old) }
    }

    @Test fun actualTargetGattContactReportsProgressWithoutProofAndExtensionRemainsBounded() {
        if (!Applic.isWearable) return
        negotiate()
        val token = beginWatch()
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token)))
        val cb = driver().also { it.connected() }
        SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
        reconcile()
        val progress = waitForFrame(WearMessagePath.SENSOR_CLAIM_STATUS) { it.optString("kind") == "progress" }
        assertEquals(generation, progress.getLong("generation"))
        assertEquals(token, progress.getString("ready"))
        assertEquals(serial, progress.getString("sensor"))
        assertFalse(cb.pauseRequested())
        assertTrue(Applic.app.getSharedPreferences("wear_direct_set", Context.MODE_PRIVATE).getStringSet("watch.localProved", emptySet())!!.isEmpty())
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, extended = true)))
        advance(190)
        assertTrue("actual progress permits the bounded ordinary recovery", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(WearDirectSet.watchApply(source, grantFrame(token, extended = true)))
        advance(170)
        assertFalse("duplicate extension cannot exceed absolute six-minute authority", WearDirectSet.watchPrefers(serial) == true)
        assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
    }

    @Test fun oldPeerKeepsExistingExactAckActivation() {
        if (!Applic.isWearable) return
        negotiate(common = false)
        assertTrue(WearDirectSet.watchApply(source, WearDirectSet.encode(route(cooperative = false))))
        assertEquals("ack", waitForReply().getString("kind"))
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (System.nanoTime() < end && WearDirectSet.watchPrefers(serial) != true) Thread.sleep(25)
        assertTrue(WearDirectSet.watchPrefers(serial) == true)
    }

    private fun phoneRoute(ids: Set<String> = setOf(serial)): WearDirectSet.Snapshot {
        val intent = WearDirectSet.begin(source, true)!!
        val setup = ids.map { id ->
            WearDirectSetup.begin(source, id, intent.epoch)!!.also {
                assertTrue(WearDirectSetup.acceptReceipt(source, WearDirectSetup.Receipt(it.ticket, true)))
                WearDirectSetup.finish(it)
            }
        }
        val exact = setup.mapTo(LinkedHashSet()) { it.ticket.sensor }
        return WearDirectSet.commitPreparedAll(source, intent.epoch, setup, exact.associateWith { 100L }) { exact }!!
    }
    private fun progress(snapshot: WearDirectSet.Snapshot, token: String): ByteArray = byteArrayOf(0) +
        JSONObject().put("protocol", "directSet1").put("kind", "progress").put("generation", snapshot.generation)
            .put("sensor", snapshot.lanes.keys.single()).put("ready", token).toString().toByteArray(Charsets.UTF_8)

    @Test fun sourceReadyApplicationAckAndActualDisconnectAreBothRequiredForGrant() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val cb = driver()
            val gatt = cb.connected()
            val snapshot = phoneRoute()
            assertTrue(snapshot.releaseRequired)
            reconcile()
            assertFalse(cb.pauseRequested())
            assertFalse(WearDirectSet.tryReleaseGrant(source))
            val token = "ready-test-nonce"
            // Actual source receiver commits the application ACK; its queued
            // arbitration hasn't run yet, so no release is possible.
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            assertFalse(WearDirectSet.tryReleaseGrant(source))
            assertTrue(noGrantSent())
            val proof = WearDirectSet.ReadingProof(source, snapshot.generation, snapshot.lanes.keys.single(), 101L)
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.proofFrame(proof))
            assertTrue(WearDirectSet.phoneIntent(source)!!.provedSamples.isEmpty())
            reconcile()
            assertTrue(cb.pauseRequested())
            assertFalse("logical pause and disconnect request alone must not grant", WearDirectSet.tryReleaseGrant(source))
            cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            val grant = waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }.getJSONObject("releaseGrant")
            assertEquals(token, grant.getString("token"))
            val first = WearDirectSet.phoneIntent(source)!!
            assertTrue(first.releasedElapsed >= first.ackElapsed)
            assertFalse(WearDirectSet.tryReleaseGrant(source))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.proofFrame(proof))
            assertEquals(101L, WearDirectSet.phoneIntent(source)!!.provedSamples[snapshot.lanes.keys.single()])
            val echo = waitForFrame(WearMessagePath.BLUETOOTH) { it.optJSONObject("releaseGrant")?.optJSONObject("committed")?.optLong(snapshot.lanes.keys.single()) == 101L }
            assertEquals(token, echo.getJSONObject("releaseGrant").getString("token"))
        }
    }

    @Test fun sourceCannotCommitGrantFromAQuiescenceObservationInvalidatedBeforeRouteCommit() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val cb = driver()
            val gatt = cb.connected()
            val route = phoneRoute()
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(route, ready = "ready-race"))
            reconcile()
            cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            val result = java.util.concurrent.FutureTask<Boolean> { WearDirectSet.tryReleaseGrant(source) }
            val grantThread = Thread(result)
            synchronized(WearDirectSet) {
                grantThread.start()
                val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                while (grantThread.state != Thread.State.BLOCKED && System.nanoTime() < limit) Thread.sleep(5)
                assertEquals("grant attempt must have observed release and now be waiting to commit",
                    Thread.State.BLOCKED, grantThread.state)
                // A late framework callback invalidates the exact evidence,
                // while the logical pause remains (the old commit only checked pause).
                cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_CONNECTED)
                assertTrue(SensorOwnershipRuntime.hasStoodDown(serial))
                assertFalse(SensorOwnershipRuntime.sourceLaneQuiescedForHandoff(serial))
            }
            assertFalse("a stale quiescence observation cannot authorize a conflicting GATT", result.get(5, TimeUnit.SECONDS))
            assertTrue(noGrantSent())
            cb.onConnectionStateChange(gatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue("a newly observed exact release is allowed", WearDirectSet.tryReleaseGrant(source))
        }
    }

    @Test fun replayCannotSerializeGrantAfterEarlierLaneQuiescenceIsInvalidatedDuringSiblingScan() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val sibling = "ICAN:REPLAY$suffix"
            val a = driver()
            val b = Driver(sibling).also { SensorBluetooth.gattcallbacks.add(it) }
            val gattA = a.connected()
            val gattB = b.connected()
            val route = phoneRoute(linkedSetOf(serial, sibling))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(route, ready = "ready-replay-race"))
            reconcile()
            a.onConnectionStateChange(gattA, 0, BluetoothProfile.STATE_DISCONNECTED)
            b.onConnectionStateChange(gattB, 0, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            val current = WearDirectSet.phoneIntent(source)!!
            val first = if (SensorIdentity.matches(current.snapshot.lanes.keys.first(), serial)) a else b
            val later = if (first === a) b else a
            val firstGatt = if (first === a) gattA else gattB
            val outgoing = WearDirectSet::class.java.getDeclaredMethod("outgoingFrame", String::class.java,
                WearDirectSet.Intent::class.java, String::class.java).apply { isAccessible = true }
            fun frame(): JSONObject {
                val data = outgoing.invoke(WearDirectSet, source, current, null) as ByteArray
                return JSONObject(data.copyOfRange(1, data.size).toString(Charsets.UTF_8))
            }
            assertTrue(frame().has("releaseGrant"))
            var scans = 0
            later.discoveryCheck = {
                if (++scans == 2) {
                    // The initial lane passed quiescence. Now it reports
                    // CONNECTED while the later lane's roster is being examined.
                    first.onConnectionStateChange(firstGatt, 0, BluetoothProfile.STATE_CONNECTED)
                }
            }
            val raced = try { frame() } finally { later.discoveryCheck = null }
            assertTrue("fixture must have invalidated the earlier lane during the second scan", scans >= 2)
            assertFalse("a replay must not serialize the old grant", raced.has("releaseGrant"))
            assertTrue(SensorOwnershipRuntime.hasStoodDown(first.SerialNumber))
            first.onConnectionStateChange(firstGatt, 0, BluetoothProfile.STATE_DISCONNECTED)
            assertTrue(frame().has("releaseGrant"))
        }
    }

    @Test fun lostOffAfterGrantAdmissionHoldsSourceUntilInitialAuthorityExpires() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val cb = driver()
            val snapshot = phoneRoute()
            val token = "ready-progress-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            // The target may already have consumed grant; the OFF frame is lost.
            advance(40)
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
            reconcile()
            assertTrue(cb.pauseRequested())
            advance(100)
            reconcile()
            assertTrue("source must not reopen during original target authority", cb.pauseRequested())
            advance(41)
            reconcile()
            assertFalse(cb.pauseRequested())
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial))
        }
    }

    @Test fun exactTargetApplicationRevocationReopensSourceWithoutWaitingDeadline() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val cb = driver()
            val snapshot = phoneRoute()
            val lane = snapshot.lanes.keys.single()
            val token = "ready-revoke-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            advance(40)
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val off = WearDirectSet.phoneIntent(source)!!.snapshot
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(off))
            assertTrue("route delivery ACK alone is not target release", SensorOwnershipRuntime.blocksLocalConnection(serial))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.revokedWire(off.generation, snapshot.generation, "wrong", lane))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.revokedWire(off.generation, snapshot.generation - 1L, token, lane))
            assertTrue(SensorOwnershipRuntime.blocksLocalConnection(serial))
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.revokedWire(off.generation, snapshot.generation, token, lane))
            reconcile()
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial))
            assertFalse(cb.pauseRequested())
        }
    }

    @Test fun coldSourceCannotScheduleBluetoothBeforeFirstReconcileWhileActiveGrantIsUnproved() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val settings = Applic.app.contentResolver
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 31)
            driver()
            val snapshot = phoneRoute()
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = "ready-cold-source"))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            // Process death leaves the real persisted grant in place, without
            // the prior driver's pause/release state or a cancellation fence.
            val releases = SensorOwnershipRuntime::class.java.getDeclaredField("releaseState").apply { isAccessible = true }
                .get(SensorOwnershipRuntime) as SensorOwnershipReleaseState
            releases.resume(serial)
            SensorBluetooth.gattcallbacks.clear()
            val cold = ColdDriver(serial).also { SensorBluetooth.gattcallbacks.add(it) }
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial)) // no OFF yet
            assertFalse("actual base callback must refuse scheduling before ownership reconciliation", cold.schedule())
            assertFalse(cold.pending())
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 32)
            advance(31)
            assertFalse("a source reboot does not shorten target initial authority", cold.schedule())
            assertFalse(cold.pending())
            advance(360)
            assertTrue("grant expiry permits a cold ordinary connection", cold.schedule())
            assertTrue(cold.pending())
            cold.setPause(true)
        }
    }

    @Test fun concurrentNewTargetCannotImplicitlyDiscardTheOldGrantedRoute() {
        if (Applic.isWearable) return
        negotiate()
        park {
            driver()
            val old = phoneRoute()
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(old, ready = "ready-old-target"))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            val other = "another-watch-$suffix"
            WearProtocol.onPeerVersionReport(("v:1\n${WearDirectSet.CAPABILITY}\ncooperative-release-1").toByteArray(), other)
            val intent = WearDirectSet.begin(other, true)!!
            val setup = WearDirectSetup.begin(other, serial, intent.epoch)!!.also {
                assertTrue(WearDirectSetup.acceptReceipt(other, WearDirectSetup.Receipt(it.ticket, true)))
                WearDirectSetup.finish(it)
            }
            assertNull(WearDirectSet.commitPreparedAll(other, intent.epoch, listOf(setup)) { setOf(setup.ticket.sensor) })
            assertEquals(old, WearDirectSet.phoneIntent(source)!!.snapshot)
            assertTrue(WearDirectSet.phoneIntent(source)!!.releasedElapsed >= 0L)
            assertFalse(WearDirectSet.tryReleaseGrant(other))
            val legacy = "legacy-watch-$suffix"
            var sentLegacy = 0
            fun attemptLegacy() = WearRoutingRequest.applyPreparedRoute(legacy, true, false, serial,
                sendNetInfo = {}, sendRoute = { sentLegacy++; true }, onChanged = { _, _ -> })
            assertFalse("legacy routing cannot bypass a still-present global assignment", attemptLegacy())
            // Legacy downgrade/return removes the old effective assignment,
            // but its still-consumable initial grant fence remains durable.
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            assertTrue(WearDirectSet.phoneGrantHoldUntil(serial) > 0L)
            assertFalse("legacy routing must also respect the canceled old grant", attemptLegacy())
            assertEquals(0, sentLegacy)
        }
    }

    @Test fun sourceRebootAndDifferentTargetCannotBypassInitialGrantHold() {
        if (Applic.isWearable) return
        negotiate()
        park {
            val settings = Applic.app.contentResolver
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 21)
            val cb = driver()
            val snapshot = phoneRoute()
            val token = "ready-reboot-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            advance(40)
            assertTrue(WearDirectSet.abortGlobal(source, WearDirectSet.phoneIntent(source)!!.epoch))
            val other = "another-watch-$suffix"
            WearProtocol.onPeerVersionReport(("v:1\n${WearDirectSet.CAPABILITY}\ncooperative-release-1").toByteArray(), other)
            val intent = WearDirectSet.begin(other, true)!!
            val setup = WearDirectSetup.begin(other, serial, intent.epoch)!!.also {
                assertTrue(WearDirectSetup.acceptReceipt(other, WearDirectSetup.Receipt(it.ticket, true)))
                WearDirectSetup.finish(it)
            }
            assertNull("a different watch cannot consume the old source's release", WearDirectSet.commitPreparedAll(other, intent.epoch, listOf(setup)) { setOf(setup.ticket.sensor) })
            android.provider.Settings.Global.putInt(settings, android.provider.Settings.Global.BOOT_COUNT, 22)
            advance(31)
            reconcile()
            assertTrue("reboot cannot shorten an already consumed grant to admission TTL", cb.pauseRequested())
            assertTrue(WearDirectSet.phoneGrantHoldUntil(serial) > 0L)
            advance(360)
            reconcile()
            assertFalse(cb.pauseRequested())
            assertEquals(0L, WearDirectSet.phoneGrantHoldUntil(serial))
        }
    }

    @Test fun actualTransportProgressExtendsOnceButNeverBeyondSixMinutes() {
        if (Applic.isWearable) return
        negotiate()
        park {
            driver()
            val snapshot = phoneRoute()
            val token = "ready-progress-nonce"
            WearSensorClaimStatus.onRemoteStatus(source, WearDirectSet.ack(snapshot, ready = token))
            reconcile()
            assertTrue(WearDirectSet.tryReleaseGrant(source))
            waitForFrame(WearMessagePath.BLUETOOTH) { it.has("releaseGrant") }
            val start = WearDirectSet.phoneIntent(source)!!
            advance(170)
            WearSensorClaimStatus.onRemoteStatus(source, progress(snapshot, token))
            val extended = WearDirectSet.phoneIntent(source)!!
            assertEquals(snapshot.lanes.keys, extended.extendedLanes)
            assertTrue(extended.provedSamples.isEmpty())
            assertEquals(start.releasedElapsed, extended.releasedElapsed)
            assertEquals(start.ackElapsed, extended.ackElapsed)
            advance(20)
            assertFalse(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(source)!!))
            WearSensorClaimStatus.onRemoteStatus(source, progress(snapshot, token))
            advance(170)
            assertTrue(WearDirectSet.acquisitionExpired(WearDirectSet.phoneIntent(source)!!))
            assertTrue(WearDirectSet.abortOnPhoneFallback(source, serial, snapshot.generation, true))
            assertFalse(WearDirectSet.enabled(source)!!)
        }
    }

}
