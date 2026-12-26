package mediabackup.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class DrainerTest {
    private val target = Target(1, "DCIM/Camera/", "cam/")
    private val clock = FakeClock()
    private val media = FakeMediaSource()
    private val store = FakeObjectStore(clock)
    private val state = InMemoryStateStore()
    private val events = RecordingEvents()
    private val drainer = Drainer(media, store, state, clock, events, random = { 0.5 })

    private fun drain(mode: Mode = Mode.Background, gate: String? = null) =
        drainer.drain(target, mode, { gate }, { null })

    private fun bytes(n: Int, seed: Int = n) = Random(seed).nextBytes(n)

    private fun stateOf(relPath: String) = state.file(target.id, relPath)!!.state

    private fun remoteBytes(relPath: String) = store.objects.getValue("cam/$relPath").bytes

    @Test
    fun `first run uploads everything, newest first`() {
        media.add("old.jpg", bytes(10), mtimeSec = 100)
        media.add("new.jpg", bytes(20), mtimeSec = 200)
        clock.advanceSec(1_000)

        assertEquals(DrainResult.Drained, drain())

        assertArrayEquals(media.bytesOf("old.jpg"), remoteBytes("old.jpg"))
        assertArrayEquals(media.bytesOf("new.jpg"), remoteBytes("new.jpg"))
        assertEquals(
            listOf("cam/new.jpg", "cam/old.jpg"),
            events.lines.filter { "upload" in it }.map { it.split(" ")[2] },
        )
        assertEquals(FileState.Synced, stateOf("old.jpg"))
    }

    @Test
    fun `files uploaded earlier by another tool are adopted without uploading`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.now = 500_000
        store.put("cam/a.jpg", body(media.bytesOf("a.jpg")))
        store.calls.clear()

        assertEquals(DrainResult.Drained, drain())

        assertFalse("put" in store.calls)
        assertEquals(FileState.Synced, stateOf("a.jpg"))
    }

    @Test
    fun `an edited file archives the old object before overwriting it`() {
        val file = media.add("a.jpg", bytes(10, seed = 1), mtimeSec = 100)
        clock.advanceSec(1_000)
        drain()
        val oldEtag = store.objects.getValue("cam/a.jpg").etag
        clock.advanceSec(1_000)
        media.edit(file.mediaId, bytes(10, seed = 2), mtimeSec = clock.now / 1000)
        clock.advanceSec(1_000)

        assertEquals(DrainResult.Drained, drain())

        assertArrayEquals(bytes(10, seed = 1), store.objects.getValue("cam.overwritten/a.jpg.$oldEtag").bytes)
        assertArrayEquals(bytes(10, seed = 2), remoteBytes("a.jpg"))
    }

    @Test
    fun `a crash after the upload committed does not upload again`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.failNext("put", FaultTiming.AfterCommit) { StoreException.Transport("connection reset") }

        drain()
        assertEquals(1, store.calls.count { it == "put" })
        assertEquals(FileState.Synced, stateOf("a.jpg"))
    }

    @Test
    fun `an upload cut off mid-run is checked again during the run, not only at its end`() {
        media.add("a.jpg", bytes(10, seed = 1), mtimeSec = 100)
        media.add("b.jpg", bytes(10, seed = 2), mtimeSec = 200)
        media.add("c.jpg", bytes(10, seed = 3), mtimeSec = 300)
        clock.advanceSec(1_000)
        store.failNext("put", FaultTiming.AfterCommit) { StoreException.Transport("connection reset") }
        val seen = mutableListOf<FileState?>()
        val sixMinutesPerFile =
            Conditions {
                seen += state.files(target.id).find { it.relPath == "c.jpg" }?.state
                clock.advanceSec(6 * 60)
                null
            }

        drainer.drain(target, Mode.BackUpNow, sixMinutesPerFile) { null }

        // Before picking b: c was just cut off. Before picking a: the periodic check found it.
        assertEquals(FileState.Dirty, seen[1])
        assertEquals(FileState.Synced, seen[2])
        assertEquals(3, store.calls.count { it == "put" }, "c's first put had landed; it is not sent again")
    }

    @Test
    fun `an interrupted run leaves Uploading, which the next run checks instead of uploading blindly`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.put("cam/a.jpg", body(media.bytesOf("a.jpg")))
        state.put(
            newRecord(
                target.id,
                media.entries.values
                    .single()
                    .file,
            ).copy(state = FileState.Uploading),
        )
        state.putMeta(TargetMeta(target.id, lastFullReconcileMs = clock.now))
        store.calls.clear()

        assertEquals(DrainResult.Drained, drain())
        assertFalse("put" in store.calls)
    }

    @Test
    fun `multipart upload resumes after a failed part without re-sending finished parts`() {
        media.add("video.mp4", bytes(MIN_PART_SIZE * 2 + 5), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.failNext("uploadPart") { StoreException.Transport("timeout") }
        store.calls.clear()

        val first = drain()
        assertTrue(first is DrainResult.RetryAt, first.toString())
        clock.advanceSec(60)
        assertEquals(DrainResult.Drained, drain())

        assertArrayEquals(media.bytesOf("video.mp4"), remoteBytes("video.mp4"))
        assertEquals(1, store.calls.count { it == "createMultipart" })
        assertEquals(4, store.calls.count { it == "uploadPart" }) // 1 failed + 3 parts
        assertTrue(
            store.objects
                .getValue("cam/video.mp4")
                .etag
                .endsWith("-3"),
        )
    }

    @Test
    fun `a file edited during a multipart upload is aborted and uploaded again`() {
        val file = media.add("video.mp4", bytes(MIN_PART_SIZE + 1, seed = 1), mtimeSec = 100)
        clock.advanceSec(1_000)
        var parts = 0
        val editing =
            Drainer(media, store, state, clock, events, random = { 0.5 })
        val result =
            editing.drain(target, Mode.Background, { null }) {
                if (store.calls.count { it == "uploadPart" } == 1 && parts++ == 0) {
                    media.edit(file.mediaId, bytes(MIN_PART_SIZE + 1, seed = 2), mtimeSec = 900)
                }
                null
            }

        assertEquals(DrainResult.Drained, result)
        assertArrayEquals(bytes(MIN_PART_SIZE + 1, seed = 2), remoteBytes("video.mp4"))
        assertTrue("abort" in store.calls)
        assertEquals(0, store.pendingUploadCount)
    }

    @Test
    fun `without location access nothing is uploaded and the target is blocked`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        media.locationAccess = false
        clock.advanceSec(1_000)

        val result = drain()

        assertEquals(BlockCause.LocationAccess, (result as DrainResult.Blocked).cause)
        assertFalse("put" in store.calls)
        assertTrue(state.meta(target.id).locationAccessDenied)
        assertEquals(FileState.Pending, stateOf("a.jpg"))
    }

    @Test
    fun `auth failures block the target`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        store.failNext("serverTime") { StoreException.Auth("InvalidAccessKeyId") }

        assertEquals(BlockCause.Auth, (drain() as DrainResult.Blocked).cause)
        assertTrue(state.meta(target.id).authFailed)
    }

    @Test
    fun `gates stop the upload loop but the scan still records new files`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)

        assertEquals(DrainResult.Stopped("waiting for Wi-Fi"), drain(gate = "waiting for Wi-Fi"))
        assertEquals(FileState.Pending, stateOf("a.jpg"))
        assertEquals(DrainResult.Drained, drain(mode = Mode.BackUpNow))
    }

    @Test
    fun `five transient failures in a row open the breaker`() {
        repeat(6) { media.add("f$it.jpg", bytes(10, seed = it), mtimeSec = 100L + it) }
        clock.advanceSec(1_000)
        repeat(5) { store.failNext("put") { StoreException.Server("503 SlowDown") } }

        val result = drain()

        assertTrue((result as DrainResult.Stopped).reason.startsWith("too many failures"))
        assertTrue(drain() is DrainResult.Stopped)
        clock.advanceSec(16 * 60)
        assertEquals(DrainResult.Drained, drain())
    }

    @Test
    fun `an unreachable bucket opens the breaker instead of being retried every minute`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)

        repeat(4) {
            store.failNext("serverTime") { StoreException.Transport("no route to host") }
            assertTrue((drain() as DrainResult.Stopped).reason.startsWith("bucket unreachable"))
        }
        store.failNext("serverTime") { StoreException.Transport("no route to host") }
        assertTrue((drain() as DrainResult.Stopped).reason.startsWith("too many failures"))

        clock.advanceSec(16 * 60)
        assertEquals(DrainResult.Drained, drain())
        assertEquals(0, state.meta(target.id).consecutiveTransientFailures)
    }

    @Test
    fun `a file that changes under its upload is uploaded as it is now, even if a scan already saw the change`() {
        var duringStat: (() -> Unit)? = null
        val watched =
            object : MediaSource by media {
                override fun stat(target: Target, mediaId: Long): LocalFile? {
                    duringStat?.also { duringStat = null }?.invoke()
                    return media.stat(target, mediaId)
                }
            }
        val drainer = Drainer(watched, store, state, clock, events, random = { 0.5 })
        val file = media.add("a.jpg", bytes(10, seed = 1), mtimeSec = 100)
        clock.advanceSec(1_000)
        // The edit lands as the upload starts; a scan records it and moves the scan cursor past it
        // before the upload reports back, so no later scan mentions the file again.
        duringStat = {
            media.edit(file.mediaId, bytes(12, seed = 2), mtimeSec = clock.now / 1000)
            drainer.scan(target)
        }
        var turns = 0

        val result = drainer.drain(target, Mode.Background, { null }, { if (++turns > 100) "still looping" else null })

        assertEquals(DrainResult.Drained, result)
        assertArrayEquals(bytes(12, seed = 2), remoteBytes("a.jpg"))
    }

    @Test
    fun `a file deleted just before its upload is forgotten at once`() {
        val file = media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        drain(gate = "waiting for Wi-Fi")
        assertEquals(FileState.Pending, stateOf("a.jpg"))
        var once: (() -> Unit)? = { media.remove(file.mediaId) }
        val vanishing =
            object : MediaSource by media {
                override fun stat(target: Target, mediaId: Long): LocalFile? {
                    once?.also { once = null }?.invoke()
                    return media.stat(target, mediaId)
                }
            }

        val result = Drainer(vanishing, store, state, clock, events).drain(target, Mode.Background, { null }, { null })

        assertEquals(DrainResult.Drained, result)
        assertEquals(null, state.file(target.id, "a.jpg"))
        assertFalse("put" in store.calls)
    }

    @Test
    fun `deleting a local file forgets it and leaves the bucket alone`() {
        val file = media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        drain()
        media.remove(file.mediaId)

        drain()

        assertEquals(null, state.file(target.id, "a.jpg"))
        assertTrue("cam/a.jpg" in store.objects)
    }

    @Test
    fun `another tool's unfinished upload is left alone for a week, then aborted`() {
        store.createMultipart("cam/forgotten.mp4")
        drain()
        assertEquals(1, store.pendingUploadCount, "it may still be running")

        clock.advanceSec(8 * 24 * 60 * 60)
        drain()
        assertEquals(0, store.pendingUploadCount)
    }

    @Test
    fun `a 200 is not proof - a put that stored nothing is found and repeated`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.lieOnNextPut(FakeObjectStore.Lie.StoreNothing)

        val first = drain()

        assertTrue(first is DrainResult.Drained || first is DrainResult.RetryAt, first.toString())
        clock.advanceSec(3_600)
        assertEquals(DrainResult.Drained, drain())
        assertArrayEquals(media.bytesOf("a.jpg"), remoteBytes("a.jpg"))
        assertEquals(2, store.calls.count { it == "put" })
        assertEquals(FileState.Synced, stateOf("a.jpg"))
    }

    @Test
    fun `different bytes in the bucket are never taken as backed up`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.lieOnNextPut(FakeObjectStore.Lie.StoreOtherBytes)

        drain()
        assertTrue(stateOf("a.jpg") != FileState.Synced)
        clock.advanceSec(3_600)
        drain()

        assertArrayEquals(media.bytesOf("a.jpg"), remoteBytes("a.jpg"))
        assertEquals(FileState.Synced, stateOf("a.jpg"))
    }

    @Test
    fun `a wrong ETag in the answer means the upload is repeated`() {
        media.add("a.jpg", bytes(10), mtimeSec = 100)
        clock.advanceSec(1_000)
        store.lieOnNextPut(FakeObjectStore.Lie.ReturnWrongEtag)

        drain()
        assertTrue(stateOf("a.jpg") != FileState.Synced)
        clock.advanceSec(3_600)
        assertEquals(DrainResult.Drained, drain())
        assertEquals(FileState.Synced, stateOf("a.jpg"))
    }

    private fun body(bytes: ByteArray): Body {
        val md5 =
            java.security.MessageDigest
                .getInstance("MD5")
                .digest(bytes)
        val sha =
            java.security.MessageDigest
                .getInstance("SHA-256")
                .digest(bytes)
        return Body(bytes, bytes.size, md5, sha)
    }
}
