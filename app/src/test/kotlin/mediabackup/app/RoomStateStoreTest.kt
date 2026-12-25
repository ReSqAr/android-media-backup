package mediabackup.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import mediabackup.app.data.BackupDatabase
import mediabackup.app.data.RoomStateStore
import mediabackup.core.Body
import mediabackup.core.DrainResult
import mediabackup.core.Drainer
import mediabackup.core.FakeClock
import mediabackup.core.FakeMediaSource
import mediabackup.core.FakeObjectStore
import mediabackup.core.FileState
import mediabackup.core.MIN_PART_SIZE
import mediabackup.core.Mode
import mediabackup.core.RecordingEvents
import mediabackup.core.StoreException
import mediabackup.core.Target
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.MessageDigest
import kotlin.random.Random

/** The core's drain scenarios, with Room in place of the in-memory state store. */
@RunWith(RobolectricTestRunner::class)
class RoomStateStoreTest {
    private val db =
        Room
            .inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), BackupDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    private val target = Target(1, "DCIM/Camera/", "cam/")
    private val clock = FakeClock()
    private val media = FakeMediaSource()
    private val store = FakeObjectStore(clock)
    private val state = RoomStateStore(db)
    private val drainer = Drainer(media, store, state, clock, RecordingEvents(), random = { 0.5 })

    @After
    fun close() = db.close()

    private fun drain() = drainer.drain(target, Mode.Background, { null }, { null })

    @Test
    fun `uploads newest first, adopts existing objects and survives an edit`() {
        val old = media.add("old.jpg", Random(1).nextBytes(10), mtimeSec = 100)
        media.add("new.jpg", Random(2).nextBytes(20), mtimeSec = 200)
        val adopted = Random(3).nextBytes(30)
        media.add("there.jpg", adopted, mtimeSec = 50)
        clock.advanceSec(1_000)
        store.put("cam/there.jpg", body(adopted))
        store.calls.clear()

        assertEquals(DrainResult.Drained, drain())
        assertEquals(2, store.calls.count { it == "put" })
        assertEquals(listOf(FileState.Synced), state.files(1).map { it.state }.distinct())

        clock.advanceSec(1_000)
        media.edit(old.mediaId, Random(4).nextBytes(11), mtimeSec = clock.now / 1000)
        clock.advanceSec(10)
        drainer.scan(target)
        assertEquals(FileState.Dirty, state.file(1, "old.jpg")!!.state)
        assertEquals(DrainResult.Drained, drain())
        assertArrayEquals(media.bytesOf("old.jpg"), store.objects.getValue("cam/old.jpg").bytes)
        assertTrue(store.objects.keys.any { it.startsWith("cam.overwritten/old.jpg.") })
    }

    @Test
    fun `multipart sessions and parts persist across a failed part`() {
        media.add("video.mp4", Random(5).nextBytes(MIN_PART_SIZE * 2 + 5), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.failNext("uploadPart") { StoreException.Transport("timeout") }
        store.calls.clear()

        assertTrue(drain() is DrainResult.RetryAt)
        assertEquals(1, state.sessions(1).size)
        clock.advanceSec(60)
        assertEquals(DrainResult.Drained, drain())

        assertArrayEquals(media.bytesOf("video.mp4"), store.objects.getValue("cam/video.mp4").bytes)
        assertEquals(1, store.calls.count { it == "createMultipart" })
        assertEquals(0, state.sessions(1).size)
        assertEquals(FileState.Synced, state.file(1, "video.mp4")!!.state)
    }

    @Test
    fun `reset forgets a target`() {
        media.add("a.jpg", Random(6).nextBytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        drain()
        state.reset(1)
        assertEquals(0, state.files(1).size)
        assertEquals(0L, state.meta(1).lastFullReconcileMs)
    }

    private fun body(bytes: ByteArray) =
        Body(
            bytes,
            bytes.size,
            MessageDigest.getInstance("MD5").digest(bytes),
            MessageDigest.getInstance("SHA-256").digest(bytes),
        )
}
