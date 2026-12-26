package tk.glucodata

import android.content.Context
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implements
import org.robolectric.annotation.Implementation
import org.junit.Assume.assumeFalse

/** Exercise Auto's real provisioning entrypoint and strict receiver with a
 * deterministic Data Layer. In particular transport success alone is not setup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = NativeHistoryTestApplication::class, shadows = [AutoStandbyNatives::class])
class AutoStandbySetupTests {
    private val source = "SIBI:TESTAUTOPRIMARY"
    private val second = "SIBI:TESTAUTOSECONDARY"
    private val independentlySelected = "SIBI:OTHERWATCH"
    @get:Rule val testName = TestName()
    private val node get() = "watch-auto-standby-" + testName.methodName
    private val prefs get() = Applic.app.getSharedPreferences("tk.glucodata_preferences", Context.MODE_PRIVATE)
    private val lane = AutoSensorSwitch.ProvisionLane(source, managed = true, dexcom = false, phoneReads = true, peerReads = false)
    private val sibling = lane.copy(sensor = second)
    private val now = 1_800_000_000_000L
    private fun record(id: String) = "$id||Demo|eu|TEST||"

    @Before fun init() {
        Applic.app = RuntimeEnvironment.getApplication() as NativeHistoryTestApplication
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "phone")
        WearProtocol.onPeerVersionReport(WearProtocol.handshake(), "phone-to-other-watch")
        prefs.edit().clear().putBoolean(AutoSensorSwitch.PREF_KEY, true)
            .putStringSet("sibionics_managed_sensors", setOf(record(source), record(second), record(independentlySelected)))
            .putLong("sibionics_test_cursor_$source", 17L).putLong("sibionics_test_cursor_$second", 27L)
            .putLong("sibionics_test_cursor_$independentlySelected", 42L).commit()
        listOf("wear_auto_switch_provisioned", "wear_routing_request", "wear_direct_setup", "wear_direct_set").forEach {
            Applic.app.getSharedPreferences(it, Context.MODE_PRIVATE).edit().clear().commit()
        }
        WearDirectSetup.cancelAll()
        SensorBluetooth.gattcallbacks.clear()
        SensorIdentity.invalidateCaches()
        ManagedCurrentSensor.set(independentlySelected)
    }

    @After fun finish() {
        WearDirectSetup.cancelAll()
        SensorIdentity.invalidateCaches()
        ManagedCurrentSensor.invalidate()
    }

    private inner class Transport(val deliversReceipt: Boolean,
                                  val modern: Boolean = true) : AutoSensorSwitch.ProvisionTransport {
        val sent = mutableListOf<JSONObject>()
        val receipts = mutableListOf<Boolean>()
        var beforeApply: () -> Unit = {}
        override fun capability() = modern
        override fun send(payload: ByteArray): Boolean {
            sent += JSONObject(payload.toString(Charsets.UTF_8))
            return true // transport took the bytes, but does not confirm application
        }
        override fun prepare(request: WearDirectSetup.Pending, payload: ByteArray): Boolean =
            WearDirectSetup.awaitKnownCapability(request, payload, true, { true }, send = { wire ->
                send(wire)
                if (deliversReceipt) {
                    beforeApply()
                    val receipt = WearDirectSetup.applyReceived(Applic.app, "phone", wire, request.ticket,
                        ready = { ManagedSensorHandoff.directReceiptReady(Applic.app, wire, request.ticket.sensor) }) {
                        ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, request.ticket.sensor)
                    } ?: error("setup request rejected without receipt")
                    receipts += receipt.applied
                    assertFalse(WearDirectSetup.acceptReceipt("other-watch", receipt))
                    assertFalse(WearDirectSetup.acceptReceipt(node, receipt.copy(ticket = receipt.ticket.copy(sensor = independentlySelected))))
                    WearDirectSetup.acceptReceipt(node, receipt)
                }
                true
            }, wait = {}, allowNativeLegacy = false)
    }

    @Test fun staleNonReadingPhoneRechecksAiDexStandbyWithoutOverwritingWatchCursorAndFallback() {
        val aidex = "X-222227QA01"
        prefs.edit().putStringSet("aidex_sensors", setOf("$aidex|AA:BB:CC:DD:EE:FF")).commit()
        SensorIdentity.invalidateCaches()
        val native = Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
        native.edit().clear().commit()
        fun cursor(raw: Int, brief: Int, fallback: Int) {
            native.edit().putInt("historyRawNextIndex_$aidex", raw)
                .putInt("historyBriefNextIndex_$aidex", brief)
                .putInt("historyFallbackIndex_$aidex", brief)
                .putInt("historyFallbackGlucose_$aidex", fallback).commit()
        }
        fun read() = listOf("historyRawNextIndex", "historyBriefNextIndex", "historyFallbackIndex", "historyFallbackGlucose")
            .map { native.getInt("${it}_$aidex", -1) }
        val collecting = AutoSensorSwitch.ProvisionLane(aidex, managed = true, dexcom = false, phoneReads = true, peerReads = false)
        val t = Transport(deliversReceipt = true)
        cursor(50, 40, 100)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(collecting) }, t, now)
        assertTrue("the original authoritative setup is acknowledged", t.receipts.last())
        val initial = t.sent.size
        if (Applic.isWearable) {
            // Exercise the same strict receiver in the Wear flavor; only the
            // phone side actually owns the reunion invalidation callback.
            Applic.app.getSharedPreferences("wear_auto_switch_provisioned", Context.MODE_PRIVATE).edit().clear().commit()
        } else AutoSensorSwitch.onPeerReachable(node)
        // The sender's old persisted checkpoint is captured first; reuse this
        // Robolectric context as the receiver after the send to model the watch
        // advancing independently while the phone had no accepted reading.
        cursor(50, 40, 100)
        t.beforeApply = { cursor(150, 140, 123) }
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(collecting.copy(phoneReads = false)) },
            t, now + 60_000L)
        assertTrue("reunion rechecks application readiness", t.sent.size > initial)
        assertTrue(t.receipts.last())
        assertEquals("do not rewind either history lane or decouple its fallback", listOf(150, 140, 140, 123), read())
    }

    @Test fun connectedButPastCadenceAiDexCannotExportItsOldDownloadCheckpoint() {
        val aidex = "X-TESTCADENCE01"
        prefs.edit().putStringSet("aidex_sensors", setOf("$aidex|AA:BB:CC:DD:EE:FF")).commit()
        val native = Applic.app.getSharedPreferences("AiDexNativePrefs", Context.MODE_PRIVATE)
        val fields = listOf("historyRawNextIndex", "historyBriefNextIndex", "historyFallbackIndex", "historyFallbackGlucose")
            .map { "${it}_$aidex" }
        native.edit().apply { fields.forEach { putInt(it, 42) } }.commit()
        class Driver : SuperGattCallback(aidex, 0L, 0) {
            override fun getReadingIntervalMinutes() = 1
            fun connectLocally() {
                val gatt = org.robolectric.shadow.api.Shadow.newInstanceOf(android.bluetooth.BluetoothGatt::class.java)
                mBluetoothGatt = gatt
                onConnectionStateChange(gatt, 0, android.bluetooth.BluetoothProfile.STATE_CONNECTED)
            }
            fun accept(sample: Long) = markLocalReadingAccepted(sample)
        }
        val driver = Driver()
        SensorBluetooth.gattcallbacks.add(driver)
        SensorIdentity.invalidateCaches()
        try {
            SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
            driver.connectLocally()
            driver.accept(System.currentTimeMillis())
            assertTrue(SensorOwnershipRuntime.readsLocally(aidex))
            assertTrue(SensorOwnershipRuntime.freshLocalReadingSample(aidex, strict = true) != null)
            fun lanes() = AutoSensorSwitch.eligibleProvisionLanes(Applic.app)
            assertTrue(lanes().single { SensorIdentity.matches(it.sensor, aidex) }.phoneReads)
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121))
            assertTrue("the previous loose connected-owner window still regards this source as fresh",
                SensorOwnershipRuntime.hasFreshLocalReadingProof(aidex))
            assertNull("an accepted sample outside its declared cadence is not a setup checkpoint source",
                SensorOwnershipRuntime.freshLocalReadingSample(aidex, strict = true))
            val t = Transport(deliversReceipt = false)
            AutoSensorSwitch.provisionNow(Applic.app, node, source, ::lanes, t, now)
            val sent = t.sent.first().getJSONArray("entries")
            val keys = (0 until sent.length()).map { sent.getJSONObject(it).getString("key") }
            assertTrue("credential/setup roster is still sent", "aidex_sensors" in keys)
            assertTrue("an expired source receipt cannot overwrite any coupled cursor field", fields.none { it in keys })
        } finally {
            SensorBluetooth.gattcallbacks.remove(driver)
            SensorOwnershipRuntime.onLocalBluetoothStateChanged(false)
            SensorOwnershipRuntime.onLocalBluetoothStateChanged(true)
            SensorIdentity.invalidateCaches()
        }
    }

    @Test fun missingApplicationReceiptRemainsDueInsteadOfSuppressingSetupForAnHour() {
        val t = Transport(deliversReceipt = false)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now)
        val firstAttempts = t.sent.size
        assertTrue(firstAttempts > 0)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now + 1_000L)
        assertEquals("retry must be bounded", firstAttempts, t.sent.size)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now + 60_000L)
        assertTrue("transport alone must not suppress a later attempt", t.sent.size > firstAttempts)
        assertFalse(WearRoutingRequest.directRequested(node))
    }

    @Test fun exactReceivedApplicationIsPerLaneAndDoesNotMutateSelectionOrDirect() {
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, sibling) }, t, now)
        assertEquals(setOf(source, second), t.sent.mapNotNull {
            it.optJSONObject("directSetupRequest")?.optString("sensor")
        }.toSet())
        assertEquals(independentlySelected, ManagedCurrentSensor.get())
        assertEquals(42L, prefs.getLong("sibionics_test_cursor_$independentlySelected", -1L))
        assertFalse(WearRoutingRequest.directRequested(node))
        assertNull(WearDirectSet.phoneIntent(node))
        assertNull(WearRoutingRequest.currentCommand(node))
        val count = t.sent.size
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, sibling) }, t, now + 60_000L)
        assertEquals("positive receipt may suppress regular refresh", count, t.sent.size)
        AutoSensorSwitch.provisionNow(Applic.app, node, source,
            { listOf(lane.copy(phoneReads = false), sibling.copy(phoneReads = false)) }, t, now + 3_600_000L)
        assertEquals("no stale refresh while the phone does not read the sensor", count, t.sent.size)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, sibling) }, t, now + 3_600_000L)
        assertEquals("successful standby setup refreshed at the existing hourly cadence", count + 2, t.sent.size)
    }

    @Test fun negativeActualReceiverReceiptRetriesInsteadOfMarkingSetupReady() {
        // Simulate the lane record disappearing after roster enumeration. The
        // actual strict receiver rejects this envelope, despite send success.
        prefs.edit().putStringSet("sibionics_managed_sensors", setOf(record(second), record(independentlySelected)))
            .remove("sibionics_test_cursor_$source").commit()
        SensorIdentity.invalidateCaches()
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now)
        val firstAttempts = t.sent.size
        assertTrue(firstAttempts > 0)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now + 60_000L)
        assertTrue("negative application must remain due", t.sent.size > firstAttempts)
        assertEquals(listOf(false, false), t.receipts)
        assertNull(WearDirectSet.phoneIntent(node))
    }

    @Test fun explicitDirectSetupHasPriorityOverBackgroundStandby() {
        val direct = WearDirectSetup.begin(node, source)!!
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, sibling) }, t, now)
        assertTrue("standby must not send while Direct is preparing", t.sent.isEmpty())
        assertTrue(WearDirectSetup.current(direct))
    }

    @Test fun secondaryDexcomIsAnExactSetupCandidateRatherThanFilteredAsNotManaged() {
        val dex = AutoSensorSwitch.ProvisionLane("TESTDEXCOM", managed = false, dexcom = true,
            phoneReads = true, peerReads = false)
        val t = Transport(deliversReceipt = false)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, dex) }, t, now)
        assertTrue(t.sent.any { it.optJSONObject("directSetupRequest")?.optString("sensor") == dex.sensor })
    }

    @Test fun olderPeerStillReceivesLegacyPrimaryAndScopedManagedSecondary() {
        val t = Transport(deliversReceipt = false, modern = false)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, sibling) }, t, now)
        assertEquals(2, t.sent.size)
        assertEquals(1, t.sent.single { it.getString("managedSensorId") == source }.getInt("version"))
        assertEquals(2, t.sent.single { it.getString("managedSensorId") == second }.getInt("version"))
        assertTrue(t.sent.none { it.has("directSetupRequest") })
        assertNull(WearDirectSet.phoneIntent(node))
        val modern = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, sibling) }, modern, now + 60_000L)
        assertEquals("legacy transport cache must not stand in for receipt after upgrade", 2, modern.sent.size)
        assertTrue(modern.sent.all { it.has("directSetupRequest") })
    }

    @Test fun newLaneIsPreparedImmediatelyEvenIfPreviousLaneWasRecentlyAcknowledged() {
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now)
        assertEquals(1, t.sent.size)
        AutoSensorSwitch.provisionNow(Applic.app, node, second, { listOf(sibling) }, t, now + 60_000L)
        assertEquals(2, t.sent.size)
        assertEquals(listOf(source, second), t.sent.map { it.optJSONObject("directSetupRequest")?.optString("sensor") })
        assertEquals(independentlySelected, ManagedCurrentSensor.get())
    }

    @Test fun newlyKnownWarmupLanesCanPrepareBeforeFirstLocalReading() {
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source,
            { listOf(lane.copy(phoneReads = false), sibling.copy(phoneReads = false)) }, t, now)
        assertEquals(setOf(source, second), t.sent.mapNotNull {
            it.optJSONObject("directSetupRequest")?.optString("sensor")
        }.toSet())
        assertEquals(listOf(true, true), t.receipts)
    }

    @Test fun watchOwnedUnsupportedInactiveAndDisabledLanesSendNothing() {
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source,
            { listOf(lane.copy(peerReads = true), sibling.copy(managed = false, dexcom = false)) }, t, now)
        AutoSensorSwitch.provisionNow(Applic.app, node, null, { emptyList() }, t, now)
        prefs.edit().putBoolean(AutoSensorSwitch.PREF_KEY, false).commit()
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane, sibling) }, t, now)
        assertTrue(t.sent.isEmpty())
    }

    @Test fun directSupersedesAnInflightStandbyAndLateReceiptCannotAuthorizeAnything() {
        var direct: WearDirectSetup.Pending? = null
        val t = object : AutoSensorSwitch.ProvisionTransport {
            override fun capability() = true
            override fun send(payload: ByteArray) = true
            override fun prepare(request: WearDirectSetup.Pending, payload: ByteArray): Boolean {
                direct = WearDirectSetup.begin(node, source)!!
                // The exact receipt is delivered after Direct starts; it must
                // not complete the obsolete standby ticket or affect Direct.
                val wire = WearDirectSetup.requestPayload(payload, request.ticket)
                val receipt = WearDirectSetup.applyReceived(Applic.app, "phone", wire, request.ticket) {
                    ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, request.ticket.sensor)
                }!!
                assertFalse(WearDirectSetup.acceptReceipt(node, receipt))
                return receipt.applied
            }
        }
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now)
        assertNotNull(direct)
        assertTrue(WearDirectSetup.current(direct!!))
        assertNull(WearDirectSet.phoneIntent(node))
        assertNull(WearRoutingRequest.currentCommand(node))
    }

    @Test fun actualFailedReceiptsScheduleAtMostTwoAdditionalCoalescedAttempts() {
        val jobs = ArrayDeque<Pair<Runnable, Long>>()
        val t = Transport(deliversReceipt = false)
        var time = now
        var attempts = 0
        val run = {
            attempts++
            AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, time)
        }
        val schedule: (Runnable, Long) -> Unit = { job, delay -> jobs.addLast(job to delay) }
        AutoSensorSwitch.enqueueProvision(node, { true }, run, schedule)
        AutoSensorSwitch.enqueueProvision(node, { true }, run, schedule)
        assertEquals(1, jobs.size)
        repeat(3) { i ->
            val (job, delay) = jobs.removeFirst()
            assertEquals(if (i == 0) 0L else 30_000L, delay)
            time += delay
            job.run()
        }
        assertEquals(3, attempts)
        assertEquals(9, t.sent.size) // existing bounded three wire sends per missing receipt
        assertTrue(jobs.isEmpty())
    }

    @Test fun successfulRetryOrUnavailablePeerStopsTimerWithoutFurtherWork() {
        val jobs = ArrayDeque<Pair<Runnable, Long>>()
        var active = true
        var time = now
        var transport = Transport(deliversReceipt = false)
        var attempts = 0
        val run = {
            attempts++
            AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, transport, time)
        }
        val schedule: (Runnable, Long) -> Unit = { job, delay -> jobs.addLast(job to delay) }
        AutoSensorSwitch.enqueueProvision(node, { active }, run, schedule)
        jobs.removeFirst().first.run()
        transport = Transport(deliversReceipt = true)
        val retry = jobs.removeFirst()
        time += retry.second
        retry.first.run()
        assertEquals(listOf(true), transport.receipts)
        assertEquals(2, attempts)
        assertTrue(jobs.isEmpty())
        // Next hourly refresh fails, but the peer becomes unavailable before retry.
        time += 3_600_000L
        transport = Transport(deliversReceipt = false)
        AutoSensorSwitch.enqueueProvision(node, { active }, run, schedule)
        jobs.removeFirst().first.run()
        active = false
        jobs.removeFirst().first.run()
        assertEquals(3, attempts)
        assertTrue(jobs.isEmpty())
    }

    @Test fun standbyOffCancellationDoesNotCancelExplicitDirectTicket() {
        val standby = WearDirectSetup.tryBeginStandby(node, source)!!
        val otherDirect = WearDirectSetup.begin("other-watch", second)!!
        WearDirectSetup.cancelStandby()
        assertFalse(WearDirectSetup.current(standby))
        assertTrue(WearDirectSetup.current(otherDirect))
    }

    @Test fun noSetupIsSentFromALaneThisPhoneAlreadyReleased() {
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane.copy(stoodDown = true)) }, t, now)
        assertTrue(t.sent.isEmpty())
    }

    @Test fun reconnectRevalidatesOnlyExactNodeReceiptCache() {
        assumeFalse(Applic.isWearable) // phone owns standby provisioning receipts
        val otherNode = "$node.suffix"
        val t = Transport(deliversReceipt = true)
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now)
        val other = object : AutoSensorSwitch.ProvisionTransport {
            override fun capability() = true
            override fun send(payload: ByteArray) = true
            override fun prepare(request: WearDirectSetup.Pending, payload: ByteArray): Boolean =
                WearDirectSetup.awaitKnownCapability(request, payload, true, { true }, send = { wire ->
                    val receipt = WearDirectSetup.applyReceived(Applic.app, "phone-to-other-watch", wire, request.ticket) {
                        ManagedSensorHandoff.applyIncomingForDirect(Applic.app, wire, request.ticket.sensor)
                    } ?: error("setup request rejected")
                    WearDirectSetup.acceptReceipt(otherNode, receipt)
                    true
                }, wait = {}, allowNativeLegacy = false)
        }
        AutoSensorSwitch.provisionNow(Applic.app, otherNode, source, { listOf(lane) }, other, now)
        AutoSensorSwitch.onPeerReachable(node)
        val before = t.sent.size
        AutoSensorSwitch.provisionNow(Applic.app, node, source, { listOf(lane) }, t, now + 60_000L)
        assertEquals(before + 1, t.sent.size)
        // The other node's independent positive receipt remains rate limited.
        val noSend = Transport(deliversReceipt = false)
        AutoSensorSwitch.provisionNow(Applic.app, otherNode, source, { listOf(lane) }, noSend, now + 60_000L)
        assertTrue(noSend.sent.isEmpty())
    }

    @Test fun physicalRosterIncludesRealSecondaryDexcomWithScanAndAnchor() {
        assumeFalse(Applic.isWearable) // Dexcom's export is phone-only by design.
        val dex = DexGattCallback("TESTDEXCOM2", 42L)
        SensorBluetooth.gattcallbacks.add(dex)
        try {
            fun roster() = AutoSensorSwitch.eligibleProvisionLanes(Applic.app)
            assertTrue("the physical Dexcom is eligible without being UI primary",
                roster().any { SensorIdentity.matches(it.sensor, dex.SerialNumber) && it.dexcom })
            val t = Transport(deliversReceipt = false)
            AutoSensorSwitch.provisionNow(Applic.app, node, source, ::roster, t, now)
            assertTrue(t.sent.any {
                it.has("dexcom") && SensorIdentity.matches(it.optJSONObject("directSetupRequest")?.optString("sensor"), dex.SerialNumber)
            })
        } finally { SensorBluetooth.gattcallbacks.remove(dex) }
    }
}

@Implements(value = Natives::class, callThroughByDefault = false)
class AutoStandbyNatives {
    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun dexScanPayload(dataptr: Long): String? = if (dataptr == 42L) "SYNTHETIC-DEMO-SCAN" else null
        @JvmStatic @Implementation fun dexPeerAnchor(dataptr: Long): LongArray? = if (dataptr == 42L)
            longArrayOf(1_800_000_000L, 1, 2, 3, 4, 5) else null
    }
}
