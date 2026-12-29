package tk.glucodata

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class QualifiedSourceStockHistoryTests {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_790_000_123_456L
    private val id = "TESTSTOCK01"
    private val source = "selected-phone"
    private val profile = ByteArray(32) { 1 }
    private val changedProfile = ByteArray(32) { 2 }
    private fun sample(at: Long = now, stock: Int = 144, resolved: Int = 844) =
        QualifiedSourceStock.Sample(at, stock, resolved)
    private fun batch(
        vararg samples: QualifiedSourceStock.Sample,
        digest: ByteArray = profile,
        sensor: String = id,
    ) = QualifiedSourceStock.Batch(sensor, digest, samples.toList())

    private fun read(
        store: QualifiedSourceStockHistory,
        node: String = source,
        digest: ByteArray = profile,
        sensor: String = id,
        at: Long = now,
        validates: (QualifiedSourceStock.Sample) -> Boolean = { true },
    ) = store.read(sensor, node, digest, 1L, Long.MAX_VALUE, at, validator = validates)

    @Test fun exactStockAndSourceIdentitySurviveNewInstanceAndRejectReplay() {
        val dir = temporary.newFolder()
        val stock = sample()
        val write = QualifiedSourceStockHistory(dir)
        assertEquals(setOf(now), write.commit(batch(stock), source, now) { true }.newlyWritten)
        val restarted = QualifiedSourceStockHistory(dir)
        assertEquals(listOf(stock), read(restarted))
        assertTrue(restarted.commit(batch(stock), source, now) { true }.newlyWritten.isEmpty())
        assertTrue(read(restarted, node = "different-phone").isEmpty())
        assertTrue(read(restarted, sensor = "TESTSTOCK02").isEmpty())
        assertTrue(read(restarted, digest = changedProfile).isEmpty())
        assertTrue(read(restarted, validates = { false }).isEmpty())
        assertEquals(listOf(stock), read(restarted))
    }

    @Test fun requalificationDoesNotOverwriteStockOrRenewReceipt() {
        val store = QualifiedSourceStockHistory(temporary.newFolder())
        val stock = sample()
        val adjusted = sample(resolved = 854)
        store.commit(batch(stock), source, now) { true }
        assertTrue(store.commit(batch(adjusted, digest = changedProfile), source, now) { true }.newlyWritten.isEmpty())
        assertEquals(listOf(stock), read(store))
        assertTrue(read(store, digest = changedProfile).isEmpty())
        val conflict = sample(stock = 155, resolved = 854)
        assertTrue(store.commit(batch(conflict, digest = changedProfile), source, now, true) { true }.newlyWritten.isEmpty())
        assertEquals(listOf(stock), read(store))
        assertTrue(store.commit(batch(adjusted, digest = changedProfile), source, now, true) { true }.newlyWritten.isEmpty())
        assertEquals(emptyList<QualifiedSourceStock.Sample>(), read(store))
        assertEquals(listOf(adjusted), read(store, digest = changedProfile))
        assertTrue(store.commit(batch(sample(resolved = 855), digest = changedProfile), source, now, true) { true }.newlyWritten.isEmpty())
        assertEquals(listOf(adjusted), read(store, digest = changedProfile))
    }

    @Test fun selectedSourceSwitchDoesNotBorrowOtherSourceRows() {
        val store = QualifiedSourceStockHistory(temporary.newFolder())
        val a = sample()
        val b = sample(stock = 155, resolved = 855)
        store.commit(batch(a), source, now) { true }
        assertTrue(read(store, node = "replacement").isEmpty())
        assertTrue(store.commit(batch(b), "replacement", now) { true }.newlyWritten.isEmpty())
        assertTrue(read(store, node = "replacement").isEmpty())
        assertTrue(store.commit(batch(a), "replacement", now) { true }.newlyWritten.isEmpty())
        assertEquals(listOf(a), read(store, node = "replacement"))
        assertEquals(listOf(a), read(store))
    }

    @Test fun historyBeforeRealMarkedTerminalDoesNotConsumeLiveDisposition() {
        val dir = temporary.newFolder()
        val stock = sample()
        val writer = QualifiedSourceStockHistory(dir)
        assertEquals(setOf(now), writer.commit(batch(stock), source, now) { true }.newlyWritten)
        assertTrue(writer.read(id, source, profile, 1L, now, now, liveOnly = true) { true }.isEmpty())
        val firstLive = writer.commit(batch(stock), source, now, liveEndMs = now, liveFreshnessMs = 60_000L) { true }
        assertEquals(now, firstLive.liveAccepted)
        assertTrue(firstLive.newlyWritten.isEmpty())
        val restarted = QualifiedSourceStockHistory(dir)
        assertEquals(listOf(stock), restarted.read(id, source, profile, 1L, now, now, liveOnly = true) { true })
        assertNull(restarted.commit(batch(stock), source, now, liveEndMs = now, liveFreshnessMs = 60_000L) { true }.liveAccepted)
        assertNull(restarted.commit(batch(stock), "replacement", now, liveEndMs = now, liveFreshnessMs = 60_000L) { true }.liveAccepted)
        val old = sample(at = now - 180_000L)
        assertNull(restarted.commit(batch(old), source, now, liveEndMs = old.timestampMs, liveFreshnessMs = 60_000L) { true }.liveAccepted)
    }

    @Test fun retentionTimeWindowAndRejectedRowsCannotAdvanceReceipt() {
        val store = QualifiedSourceStockHistory(temporary.newFolder())
        val past = sample(at = now - 15L * 24L * 60L * 60L * 1000L - 1L)
        val refused = sample(at = now - 1L)
        val current = sample()
        val future = sample(at = now + 15_001L)
        val result = store.commit(batch(past, refused, current, future), source, now) { it != refused }
        assertEquals(setOf(now), result.newlyWritten)
        assertEquals(listOf(current), read(store))
        assertTrue(read(store, at = now + 15L * 24L * 60L * 60L * 1000L + 1L).isEmpty())
    }

    @Test fun corruptionAndFilesystemFailureFailClosedWithoutReceipt() {
        val dir = temporary.newFolder()
        val store = QualifiedSourceStockHistory(dir)
        val stock = sample()
        store.commit(batch(stock), source, now) { true }
        val file = dir.listFiles()!!.single()
        file.writeBytes(byteArrayOf(1, 2, 3))
        assertTrue(read(store).isEmpty())
        assertTrue(store.commit(batch(stock), source, now) { true }.newlyWritten.isEmpty())
        assertArrayEquals(byteArrayOf(1, 2, 3), file.readBytes())

        val blocked = temporary.newFile()
        val unavailable = QualifiedSourceStockHistory(File(blocked, "directory"))
        assertTrue(unavailable.commit(batch(stock), source, now) { true }.newlyWritten.isEmpty())
        assertTrue(read(unavailable).isEmpty())
    }

    @Test fun concurrentIndependentInstancesCommitOnlyOneOriginalReceipt() {
        val dir = temporary.newFolder()
        val pool = Executors.newFixedThreadPool(4)
        val barrier = CountDownLatch(1)
        try {
            val attempts = (0 until 8).map { index ->
                pool.submit<QualifiedSourceStockHistory.Commit> {
                    barrier.await()
                    val original = sample(at = now - 10L)
                    val distinct = sample(at = now - 8L + index)
                    QualifiedSourceStockHistory(dir).commit(batch(original, distinct), source, now) { true }
                }
            }
            barrier.countDown()
            val receipts = attempts.flatMap { it.get().newlyWritten }
            assertEquals(9, receipts.size)
            assertEquals(9, receipts.toSet().size)
            assertEquals(receipts.sorted(), read(QualifiedSourceStockHistory(dir)).map { it.timestampMs })
        } finally {
            pool.shutdownNow()
        }
    }
}
