/*
 * One scan or drain at a time, in the whole process.
 *
 * ```text
 *   DrainWorker   waits for the lock (a replaced drain is still finishing its request),
 *                 gives up when the system stops it
 *   ScanWorker    skips its scan while a drain runs; the drain rescans before it ends
 *   setup, remove wait, then reset the tables
 * ```
 *
 * WorkManager's unique work name already queues drains one after another, but a
 * cancelled worker keeps running until its current request returns. Without the
 * lock its late writes meet the next drain, a scan, or freshly reset tables: rows
 * read before an upload and written back after it would undo what the other wrote.
 */
package mediabackup.app.work

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class RunLock {
    private val lock = ReentrantLock()

    /** Runs [block] once no other run is active. */
    fun <T> wait(block: () -> T): T {
        lock.lock()
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    /** As [wait], but returns null without running [block] once [giveUp] says so. */
    fun <T : Any> waitUnless(giveUp: () -> Boolean, block: () -> T): T? {
        while (!lock.tryLock(POLL_MS, TimeUnit.MILLISECONDS)) if (giveUp()) return null
        return try {
            block()
        } finally {
            lock.unlock()
        }
    }

    /** Runs [block] only if nothing else is running; returns whether it ran. */
    fun ifFree(block: () -> Unit): Boolean {
        if (!lock.tryLock()) return false
        try {
            block()
        } finally {
            lock.unlock()
        }
        return true
    }

    private companion object {
        const val POLL_MS = 500L
    }
}
