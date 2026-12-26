package mediabackup.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ScanTest {
    private val target = Target(1, "DCIM/Camera/", "cam/")
    private val clock = FakeClock()
    private val media = FakeMediaSource()
    private val state = InMemoryStateStore()
    private val drainer = Drainer(media, FakeObjectStore(clock), state, clock, RecordingEvents())

    private fun scans(block: () -> Unit): List<String> {
        media.calls.clear()
        block()
        return media.calls.toList()
    }

    @Test
    fun `after a full scan, new and edited photos are found without reading every row`() {
        media.add("a.jpg", ByteArray(1), 100)
        val b = media.add("b.jpg", ByteArray(2), 100)
        assertEquals(listOf("scan"), scans { drainer.scan(target) })

        media.add("c.jpg", ByteArray(3), 200)
        media.edit(b.mediaId, ByteArray(5), 300)
        assertEquals(listOf("changedSince"), scans { drainer.scan(target) })
        assertEquals(3, state.fileCount(1))
        assertEquals(5L, state.file(1, "b.jpg")!!.size)
    }

    @Test
    fun `a deleted photo makes the counts differ and falls back to a full scan`() {
        val a = media.add("a.jpg", ByteArray(1), 100)
        media.add("b.jpg", ByteArray(2), 100)
        drainer.scan(target)

        media.remove(a.mediaId)
        assertEquals(listOf("changedSince", "scan"), scans { drainer.scan(target) })
        assertNull(state.file(1, "a.jpg"))
    }

    @Test
    fun `a rebuilt media index or six hours force a full scan`() {
        media.add("a.jpg", ByteArray(1), 100)
        drainer.scan(target)
        media.version = "v2"
        assertEquals(listOf("scan"), scans { drainer.scan(target) })
        assertEquals(listOf("changedSince"), scans { drainer.scan(target) })
        clock.advanceSec(6 * 3600)
        assertEquals(listOf("scan"), scans { drainer.scan(target) })
    }
}
