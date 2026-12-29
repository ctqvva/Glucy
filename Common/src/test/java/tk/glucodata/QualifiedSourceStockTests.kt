package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class QualifiedSourceStockTests {
    private val now = 1_790_000_123_456L
    private val sensor = "TESTSTOCK01"

    private fun profile(revision: Long = 1, exact: String = """{"v":1}""") = WearCalibrationPayload(
        sensor, revision, valuesPrecalibrated = false, hideInitialWhenCalibrated = false,
        auto = WearCalibrationMode(doubleArrayOf(100.0, 170.0, (now - 3_600_000L).toDouble())),
        raw = WearCalibrationMode(DoubleArray(0)),
        mirrorProfileJson = exact,
    )

    @Test fun exactStockAndResolvedRemainDifferentLanesAtUnroundedTime() {
        val stock = 14.4f
        val resolved = 84.4f
        val row = requireNotNull(QualifiedSourceStock.qualify(now, stock, resolved, true))
        val digest = requireNotNull(QualifiedSourceStock.profileIdentity(profile()))
        val wire = requireNotNull(QualifiedSourceStock.encode(QualifiedSourceStock.Batch(sensor, digest, listOf(row))))
        val decoded = requireNotNull(QualifiedSourceStock.decode(wire))
        assertEquals(sensor, decoded.sensorId)
        assertArrayEquals(digest, decoded.profile)
        assertEquals(row, decoded.samples.single())
        assertEquals(now, decoded.samples.single().timestampMs)
        assertEquals(stock, decoded.samples.single().stockMgdl, .001f)
        assertEquals(resolved, decoded.samples.single().resolvedMgdl, .001f)
        assertFalse(GlucoseValuePlausibility.isPlausibleMgdl(stock))
        assertTrue(GlucoseValuePlausibility.isPlausibleMgdl(resolved))
    }

    @Test fun rejectedOrAmbiguousInputNeverBecomesQualified() {
        for (bad in listOf(0f, .8f, 9.9f, 19.98f, 20f, 100f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertNull(QualifiedSourceStock.qualify(now, bad, 80f, true))
        }
        for (bad in listOf(0f, 15f, 601f, Float.NaN, Float.POSITIVE_INFINITY)) {
            assertNull(QualifiedSourceStock.qualify(now, 15f, bad, true))
        }
        assertNull(QualifiedSourceStock.qualify(now, 15f, 80f, false))
        assertNull(QualifiedSourceStock.qualify(0, 15f, 80f, true))
    }

    @Test fun exactCalibrationIdentitySurvivesTransportRevisionButRejectsProfileAndLaneChanges() {
        val source = profile()
        val digest = requireNotNull(QualifiedSourceStock.profileIdentity(source))
        val resent = requireNotNull(QualifiedSourceStock.profileIdentity(profile(999)))
        val changed = requireNotNull(QualifiedSourceStock.profileIdentity(profile(2, """{"v":2}""")))
        assertArrayEquals(digest, resent)
        assertFalse(QualifiedSourceStock.sameProfile(digest, changed))
        assertFalse(QualifiedSourceStock.sameProfile(digest, null))
        assertNull(QualifiedSourceStock.profileIdentity(source.copy(valuesPrecalibrated = true)))
        assertNull(QualifiedSourceStock.profileIdentity(source.copy(autoIntegratedByDriver = true)))
        assertNull(QualifiedSourceStock.profileIdentity(source.copy(overwriteSensorValues = true)))
        assertNull(QualifiedSourceStock.profileIdentity(source.copy(mirrorProfileJson = null)))
        assertNull(QualifiedSourceStock.profileIdentity(source.copy(auto = WearCalibrationMode(DoubleArray(0)))))
        val row = requireNotNull(QualifiedSourceStock.qualify(now, 14.4f, 84.4f, true))
        assertTrue(QualifiedSourceStock.matchesResolved(row, digest, resent, 84.4f))
        assertFalse(QualifiedSourceStock.matchesResolved(row, digest, changed, 84.4f))
        assertFalse(QualifiedSourceStock.matchesResolved(row, digest, null, 84.4f))
        assertFalse(QualifiedSourceStock.matchesResolved(row, digest, digest, 14.4f))
        assertFalse(QualifiedSourceStock.matchesResolved(row, digest, digest, 90f))
    }

    @Test fun typedEnvelopeCannotLookLikeAnOrdinaryHistoryTriple() {
        val digest = requireNotNull(QualifiedSourceStock.profileIdentity(profile()))
        val row = requireNotNull(QualifiedSourceStock.qualify(now, 15f, 90f, true))
        val batch = QualifiedSourceStock.Batch(sensor, digest, listOf(row))
        val wire = requireNotNull(WearQualifiedStockTransfer.encode(batch, true))
        assertEquals(1, wire[0].toInt())
        assertArrayEquals(byteArrayOf(0, 0, 0), wire.copyOfRange(2, 5))
        val decoded = requireNotNull(WearQualifiedStockTransfer.decode(wire))
        assertTrue(decoded.acceptedLiveEnd)
        assertEquals(listOf(row), decoded.batch.samples)
        assertNull(WearQualifiedStockTransfer.decode(wire.clone().also { it[3] = 1 }))
        assertNull(WearQualifiedStockTransfer.decode(wire.clone().also { it[1] = 127 }))
    }

    @Test fun stagedReviewDraftCannotAdvertiseOrBeEnabledByAPeer() {
        assertFalse("Do not activate before symmetric, callback and receiver gates are verified", QualifiedSourceStock.ENABLED)
        WearProtocol.resetForTest()
        try {
            val node = "TEST_CAPABILITY"
            val report = ("v:1\nclone-calibration-profile-1\n" + QualifiedSourceStock.CAPABILITY).toByteArray()
            WearProtocol.onPeerVersionReport(report, node)
            assertFalse(WearProtocol.supportsQualifiedStock(node))
            assertFalse(WearProtocol.handshake().toString(Charsets.UTF_8).contains(QualifiedSourceStock.CAPABILITY))
        } finally {
            WearProtocol.resetForTest()
        }
    }

    @Test fun malformedOrDuplicateRowsCannotDecode() {
        val digest = requireNotNull(QualifiedSourceStock.profileIdentity(profile()))
        val row = requireNotNull(QualifiedSourceStock.qualify(now, 15f, 90f, true))
        val batch = QualifiedSourceStock.Batch(sensor, digest, listOf(row))
        val wire = requireNotNull(QualifiedSourceStock.encode(batch))
        for (len in 0 until wire.size) assertNull(QualifiedSourceStock.decode(wire.copyOf(len)))
        assertNull(QualifiedSourceStock.decode(wire + byteArrayOf(0)))
        assertNull(QualifiedSourceStock.encode(QualifiedSourceStock.Batch(sensor, digest, listOf(row, row))))
        assertNull(QualifiedSourceStock.encode(QualifiedSourceStock.Batch(sensor, digest, listOf(row, row.copy(timestampMs = now - 1)))))
    }
}
