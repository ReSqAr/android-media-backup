/*
 * Live progress of the file being uploaded, for the home screen only.
 *
 * ```text
 *   shown = min(confirmed + inFlight, total)
 *   confirmed  whole parts the bucket accepted (core, after each part)
 *   inFlight   bytes of the part being sent    (S3 client, every 256 KiB)
 * ```
 *
 * Only multipart uploads report, so small photos never show a byte count.
 * Cleared when a file's upload ends (its "upload" event).
 */
package mediabackup.app.work

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import mediabackup.core.UploadProgress

data class FileProgress(val relPath: String, val sent: Long, val total: Long)

class ProgressTracker : UploadProgress {
    private val state = MutableStateFlow<FileProgress?>(null)
    val current: StateFlow<FileProgress?> = state

    @Volatile private var confirmed = 0L

    override fun confirmed(relPath: String, bytes: Long, total: Long) {
        confirmed = bytes
        state.value = FileProgress(relPath, bytes, total)
    }

    fun inFlight(bytes: Long) {
        val now = state.value ?: return
        state.value = now.copy(sent = minOf(confirmed + bytes, now.total))
    }

    fun clear() {
        confirmed = 0
        state.value = null
    }
}
