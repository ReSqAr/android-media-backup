package mediabackup.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ProgressTest {
    @Test
    fun `a multipart upload reports the bytes the bucket confirmed, part by part`() {
        val clock = FakeClock()
        val media = FakeMediaSource()
        val store = FakeObjectStore(clock)
        val state = InMemoryStateStore()
        val reported = mutableListOf<Long>()
        val drainer =
            Drainer(
                media,
                store,
                state,
                clock,
                RecordingEvents(),
                progress = { path, bytes, total ->
                    assertEquals("video.mp4", path)
                    assertEquals(20L shl 20, total)
                    reported += bytes
                },
            )
        media.add("video.mp4", ByteArray(20 shl 20) { it.toByte() }, mtimeSec = 100)
        clock.advanceSec(1_000)

        drainer.drain(Target(1, "DCIM/Camera/", "cam/"), Mode.BackUpNow, { null }, { null })

        assertEquals(listOf(0L, 8L shl 20, 16L shl 20, 20L shl 20), reported)
    }
}
