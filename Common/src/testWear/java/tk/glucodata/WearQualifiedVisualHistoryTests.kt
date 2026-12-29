package tk.glucodata

import org.junit.Assert.*
import org.junit.Test

class WearQualifiedVisualHistoryTests {
    private val now = 1_790_000_100_000L
    private val sensor = "TESTSTOCK01"

    private fun sample(time: Long) = QualifiedSourceStock.Sample(time, 144, 844)

    private fun ordinary(time: Long, value: Float = 110f) =
        GlucosePoint(time, value, 0f).also { it.sensorSerial = sensor }

    @Test fun mergesExactStockTimestampWithoutReplacingNormalizedOrdinarySample() {
        val firstMinute = now / 60_000L * 60_000L
        val first = ordinary(firstMinute)
        val duplicate = sample(firstMinute + 12_345L)
        val qualified = sample(firstMinute + 60_000L + 12_345L)
        val out = NotificationHistorySource.mergeQualifiedVisualHistory(
            listOf(first), listOf(duplicate, qualified), sensor, false, false
        )
        assertEquals(2, out.size)
        assertSame(first, out.first())
        assertEquals(qualified.timestampMs, out.last().timestamp)
        assertEquals(qualified.stockMgdl, out.last().value, 0.001f)
        assertEquals(0f, out.last().rawValue, 0f)
        assertEquals(sensor, out.last().sensorSerial)
        assertFalse(out.last().sensorStockRow)
        assertTrue(out.last().sealedDisplayValue.isNaN())
    }

    @Test fun localOwnershipKeepsHistoricalGapsButDoesNotPromoteFreshPeer() {
        val firstMinute = now / 60_000L * 60_000L
        val old = sample(firstMinute - 120_000L)
        val local = ordinary(firstMinute)
        val newer = sample(firstMinute + 120_000L)
        val out = NotificationHistorySource.mergeQualifiedVisualHistory(
            listOf(local), listOf(old, newer), sensor, false, true
        )
        assertEquals(listOf(old.timestampMs, local.timestamp), out.map { it.timestamp })
        assertSame(local, out.last())
        assertTrue(NotificationHistorySource.mergeQualifiedVisualHistory(
            emptyList(), listOf(newer), sensor, false, true
        ).isEmpty())
    }

    @Test fun mmolConversionDoesNotSubstituteResolvedOrRawValue() {
        val stock = sample(now)
        val out = NotificationHistorySource.mergeQualifiedVisualHistory(
            emptyList(), listOf(stock), sensor, true, false
        ).single()
        assertEquals(stock.timestampMs, out.timestamp)
        assertEquals(stock.stockMgdl / 18.0182f, out.value, 0.0001f)
        assertEquals(0f, out.rawValue, 0f)
    }
}
