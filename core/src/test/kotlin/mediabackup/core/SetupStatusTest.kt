package mediabackup.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SetupStatusTest {
    @Test
    fun `folder input is normalised to a key prefix`() {
        assertEquals(FolderCheck.Folder("photos/pixel11/camera/"), checkFolder(" /photos//pixel11/camera "))
        assertEquals(FolderCheck.Folder(""), checkFolder("/"))
        assertEquals("a/PXL_1.jpg", (checkFolder("a") as FolderCheck.Folder).keyFor("PXL_1.jpg"))
        assertEquals(FolderCheck.Folder("caf\u00e9/"), checkFolder("cafe\u0301"))
        assertTrue(checkFolder("photos/../etc") is FolderCheck.Invalid)
        assertTrue(checkFolder("a/ /b") is FolderCheck.Invalid)
    }

    @Test
    fun `region comes from well-known endpoints`() {
        assertEquals("nbg1", regionFromEndpoint("https://nbg1.your-objectstorage.com"))
        assertEquals("hel1", regionFromEndpoint("hel1.your-objectstorage.com/"))
        assertEquals("eu-central-1", regionFromEndpoint("https://s3.eu-central-1.amazonaws.com"))
        assertNull(regionFromEndpoint("https://minio.example.org:9000"))
    }

    @Test
    fun `connection check reports folders and classifies problems`() {
        val clock = FakeClock()
        val store = FakeObjectStore(clock)
        store.put("photos/a.jpg", body(ByteArray(1)))
        store.put("archive/b.jpg", body(ByteArray(1)))
        assertEquals(ConnectionResult.Connected(0, listOf("archive/", "photos/")), checkConnection(store, clock))

        store.failNext("listFolders") { StoreException.NoSuchBucket("NoSuchBucket") }
        assertEquals(ConnectionProblem.BucketNotFound, (checkConnection(store, clock) as ConnectionResult.Problem).kind)
        store.failNext("listFolders") { StoreException.Auth("InvalidAccessKeyId") }
        assertEquals(ConnectionProblem.Credentials, (checkConnection(store, clock) as ConnectionResult.Problem).kind)
        store.failNext("listFolders") { StoreException.Transport("unknown host") }
        assertEquals(ConnectionProblem.Unreachable, (checkConnection(store, clock) as ConnectionResult.Problem).kind)
    }

    @Test
    fun `comparison splits already there, to upload and different`() {
        val target = Target(1, "DCIM/Camera/", "cam/")
        val clock = FakeClock()
        val media = FakeMediaSource()
        val store = FakeObjectStore(clock)
        val state = InMemoryStateStore()
        val drainer = Drainer(media, store, state, clock, RecordingEvents())
        val same = ByteArray(10) { 1 }
        media.add("same.jpg", same, mtimeSec = 100)
        media.add("new.jpg", ByteArray(20), mtimeSec = 100)
        media.add("edited.jpg", ByteArray(30), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.put("cam/same.jpg", body(same))
        store.put("cam/edited.jpg", body(ByteArray(31)))

        drainer.scan(target)
        drainer.reconcileByListing(target)

        assertEquals(
            Comparison(already = Tally(1, 10), toUpload = Tally(1, 20), different = Tally(1, 30)),
            Comparison.of(state.files(1)),
        )
    }

    @Test
    fun `home status - missing count, complete, waiting and needs-you`() {
        val meta = TargetMeta(1, uploadBytesPerSec = 1_000, lastUploadMs = 5)
        val missing = Summary(mapOf(FileState.Synced to Tally(10, 100), FileState.Pending to Tally(2, 5_000)))
        val done = Summary(mapOf(FileState.Synced to Tally(10, 100)))

        assertEquals(HomeStatus.Complete(Tally(10, 100), 5), homeStatus(done, emptyList(), meta, draining = false))
        assertEquals(HomeStatus.Uploading(Tally(2, 5_000), 5), homeStatus(missing, emptyList(), meta, draining = true))
        assertEquals(
            HomeStatus.Waiting("waiting for Wi-Fi", Tally(2, 5_000)),
            homeStatus(missing, listOf(Attention.GateBlocking("waiting for Wi-Fi")), meta, draining = false),
        )
        assertEquals(
            HomeStatus.NeedsYou(Attention.Credentials, Tally(2, 5_000)),
            homeStatus(missing, listOf(Attention.Credentials), meta, draining = true),
        )
        assertNull((homeStatus(missing, emptyList(), TargetMeta(1), draining = true) as HomeStatus.Uploading).etaSec)
    }

    @Test
    fun `upload rate is a smoothed average`() {
        assertEquals(2_000, updatedRate(0, 4_000, 2_000))
        assertEquals(1_800, updatedRate(2_000, 1_000, 1_000))
    }

    @Test
    fun `failed files keep their kind and can be retried in bulk`() {
        val state = InMemoryStateStore()
        val base = FileRecord(1, "a.jpg", 1, 10, 100, FileState.Uploading)
        val unreadable = next(base, FileEvent.Finished(UploadOutcome.Unreadable("gone"), 0, 0.5))
        val tooLong = next(base.copy(relPath = "b.jpg"), FileEvent.Finished(UploadOutcome.KeyInvalid("long"), 0, 0.5))
        state.put(unreadable)
        state.put(tooLong)
        assertEquals(FailureKind.Unreadable, unreadable.failureKind)

        assertEquals(1, retryAll(state, 1, FailureKind.Unreadable))
        assertEquals(FileState.Dirty, state.file(1, "a.jpg")!!.state)
        assertNull(state.file(1, "a.jpg")!!.failureKind)
        assertEquals(FileState.Failed, state.file(1, "b.jpg")!!.state)
        assertEquals(1, retryAll(state, 1))
    }

    private fun body(bytes: ByteArray) =
        Body(
            bytes,
            bytes.size,
            java.security.MessageDigest
                .getInstance("MD5")
                .digest(bytes),
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(bytes),
        )
}
