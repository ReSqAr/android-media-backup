package mediabackup.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RulesTest {
    private val target = Target(1, "DCIM/Camera/", "phones/pixel11/camera/")
    private val local = LocalFile(7, "PXL_1.jpg", 100, mtimeSec = 1_000)

    @Test
    fun `key mapping mirrors the folder below the prefix`() {
        assertEquals("sub/PXL_1.jpg", Keys.relPath("DCIM/Camera/", "DCIM/Camera/sub/", "PXL_1.jpg"))
        assertEquals("phones/pixel11/camera/PXL_1.jpg", Keys.objectKey(target, "PXL_1.jpg"))
        assertEquals(
            "phones/pixel11/camera.overwritten/PXL_1.jpg.5d41",
            Keys.archiveKey(target, "PXL_1.jpg", "\"5d41\""),
        )
    }

    @Test
    fun `relative paths are NFC normalised`() {
        val decomposed = "u\u0308.jpg"
        assertEquals("\u00fc.jpg", Keys.relPath("DCIM/Camera/", "DCIM/Camera/", decomposed))
    }

    @Test
    fun `keys over 1024 bytes are rejected`() {
        assertNull(Keys.invalidReason("a".repeat(1024)))
        assertTrue(Keys.invalidReason("ü".repeat(513)) != null)
    }

    @Test
    fun `sync rule compares size and upload time within the measured clock skew`() {
        val tolerance = toleranceSec(clockSkewSec = -3)
        assertEquals(5, tolerance)
        assertFalse(matches(local, null, tolerance))
        assertTrue(matches(local, RemoteObject("k", 100, 2_000, "e"), tolerance))
        assertFalse(matches(local, RemoteObject("k", 99, 2_000, "e"), tolerance))
        assertTrue(matches(local, RemoteObject("k", 100, 1_000 - 5, "e"), tolerance))
        assertFalse(matches(local, RemoteObject("k", 100, 1_000 - 6, "e"), tolerance))
    }

    @Test
    fun `backoff doubles from 30 s and is capped at 6 h`() {
        assertEquals(30_000, backoffMs(1, 0.5))
        assertEquals(60_000, backoffMs(2, 0.5))
        assertEquals(6 * 3600_000L, backoffMs(30, 0.5))
        assertEquals(24_000, backoffMs(1, 0.0))
    }
}
