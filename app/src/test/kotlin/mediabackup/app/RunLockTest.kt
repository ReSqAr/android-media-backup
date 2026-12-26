package mediabackup.app

import mediabackup.app.work.RunLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread

class RunLockTest {
    private val lock = RunLock()

    /** Holds the lock on another thread until the returned latch is counted down. */
    private fun holdElsewhere(): CountDownLatch {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        thread {
            lock.wait {
                held.countDown()
                release.await()
            }
        }
        held.await()
        return release
    }

    @Test
    fun `a scan is skipped while a drain runs, and runs when nothing does`() {
        val release = holdElsewhere()
        assertFalse(lock.ifFree { error("ran during another run") })
        release.countDown()

        var ran = false
        while (!lock.ifFree { ran = true }) Thread.sleep(10)
        assertTrue(ran)
    }

    @Test
    fun `a drain waits for the previous one, and gives up when it is stopped`() {
        val release = holdElsewhere()
        assertNull(lock.waitUnless({ true }) { "ran" })

        thread {
            Thread.sleep(100)
            release.countDown()
        }
        assertEquals("ran", lock.waitUnless({ false }) { "ran" })
    }
}
