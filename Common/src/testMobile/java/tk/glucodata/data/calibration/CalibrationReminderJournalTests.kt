package tk.glucodata.data.calibration

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import tk.glucodata.data.HistoryDatabase
import tk.glucodata.data.calibration.CalibrationReminderPolicy.MINUTE
import tk.glucodata.data.calibration.CalibrationReminderPolicy.RECOVERY
import tk.glucodata.data.journal.JournalEntryEntity
import tk.glucodata.data.journal.JournalEntryType

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class CalibrationReminderJournalTests {
    @Test fun recoveryIncludesLongActivitiesByEndTime() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(), HistoryDatabase::class.java,
        ).allowMainThreadQueries().build()
        try {
            val now = 1_700_000_000_000L
            val dao = db.journalDao()
            val activity = JournalEntryEntity(
                timestamp = now - 25 * 60 * MINUTE, durationMinutes = 25 * 60 - 30,
                entryType = JournalEntryType.ACTIVITY.storageValue, sensorSerial = null,
                title = "exercise", note = null, amount = null, glucoseValueMgDl = null,
                intensity = null, insulinPresetId = null, source = "health_connect",
                sourceRecordId = null, createdAt = now, updatedAt = now,
            )
            val recovering = dao.upsertEntry(activity)
            val ongoing = dao.upsertEntry(activity.copy(durationMinutes = 26 * 60))
            dao.upsertEntry(activity.copy(durationMinutes = 24 * 60))
            dao.upsertEntry(activity.copy(timestamp = now + MINUTE))
            val carbs = activity.copy(entryType = JournalEntryType.CARBS.storageValue)
            dao.upsertEntry(carbs)
            val recent = dao.upsertEntry(carbs.copy(timestamp = now - MINUTE, durationMinutes = null))
            val rows = dao.getEntriesOverlapping(now - RECOVERY, now)
            assertEquals(setOf(recovering, ongoing, recent), rows.map { it.id }.toSet())
        } finally {
            db.close()
        }
    }
}
