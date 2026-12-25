/*
 * Live progress of the file being uploaded, for the home screen only.
 *
 * ```text
 *   shown = min(confirmed + inFlight, total)
 *   confirmed  whole parts the bucket accepted (core, after each part)
 *   inFlight   bytes of the part being sent    (S3 client, every 256 KiB)
 * ```
 *
 * Byte counts in between are published at most once a second (a new file and a
 * confirmed part always at once): the screen needs no more, and fewer updates mean
 * less recomposition during a long backup.
 *
 * Replaced when the next file starts, so a finished file keeps its full ring
 * while it fades out; cleared when the drain ends.
 */
package mediabackup.app.work

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mediabackup.core.UploadProgress

data class FileProgress(val relPath: String, val sent: Long, val total: Long)

class ProgressTracker : UploadProgress {
    private val state = MutableStateFlow<FileProgress?>(null)
    val current: StateFlow<FileProgress?> = state

    @Volatile private var confirmed = 0L

    @Volatile private var lastPublishMs = 0L

    override fun confirmed(relPath: String, bytes: Long, total: Long) {
        confirmed = bytes
        lastPublishMs = SystemClock.elapsedRealtime()
        state.value = FileProgress(relPath, bytes, total)
    }

    fun inFlight(bytes: Long) {
        val now = state.value ?: return
        val nowMs = SystemClock.elapsedRealtime()
        if (nowMs - lastPublishMs < PUBLISH_INTERVAL_MS) return
        lastPublishMs = nowMs
        state.value = now.copy(sent = minOf(confirmed + bytes, now.total))
    }

    fun clear() {
        confirmed = 0
        state.value = null
    }
}

private const val PUBLISH_INTERVAL_MS = 1_000L
