package mediabackup.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import mediabackup.app.data.BackupDatabase
import mediabackup.app.data.EventEntity
import mediabackup.app.ui.dayAndTime
import mediabackup.app.ui.dayName
import mediabackup.app.ui.uploadTally
import mediabackup.core.Tally
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class ActivityTest {
    private val db =
        Room
            .inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()

    private fun log(kind: String, message: String, level: String = "Info") =
        db.dao().insertEvent(EventEntity(ts = 1, level = level, kind = kind, message = message))

    private fun lastUpload() = uploadTally(runBlocking { db.dao().lastRunUploadsFlow().first() })

    @Test
    fun `last upload counts the latest run that uploaded, not empty runs after it or failed attempts`() {
        assertEquals(Tally(0, 0), lastUpload())
        log("drain", "started (Background, app 0.4.2, thermal status 0)")
        log("upload", "cam/old.jpg (100 B)")
        log("drain", "started (Background, app 0.4.2, thermal status 0)")
        log("upload", "cam/a (1).jpg (20 B)")
        log("upload", "cam/b.jpg: Transient(reason=reset)", level = "Warn")
        log("upload", "cam/b.jpg (3 B)")
        log("drain", "all files synced")
        log("drain", "started (Background, app 0.4.2, thermal status 0)")
        log("drain", "all files synced")

        assertEquals(Tally(2, 23), lastUpload())
    }

    @Test
    fun `days have names and every time keeps its clock time`() {
        val today = LocalDate.of(2026, 12, 27)

        fun at(day: LocalDate) =
            day
                .atTime(20, 47)
                .atZone(ZoneId.systemDefault())
                .toInstant()
                .toEpochMilli()
        assertEquals("Today", dayName(today, today))
        assertEquals("Friday 25 December", dayName(today.minusDays(2), today))
        assertEquals("Yesterday 20:47", dayAndTime(at(today.minusDays(1)), today))
        assertEquals("25 Dec 20:47", dayAndTime(at(today.minusDays(2)), today))
        assertEquals("Never", dayAndTime(0, today))
    }
}
