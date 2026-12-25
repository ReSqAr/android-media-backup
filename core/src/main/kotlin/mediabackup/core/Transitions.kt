/*
 * The per-file state machine (design §6.1) as one pure function.
 *
 * ```text
 *  Scanned(new/changed)        Startup: Uploading → Dirty
 *        │
 *        v
 *     Dirty ──Checked(matches)──────────────────────────────> Synced
 *        │ Checked(!matches)                                    │ Checked(!matches)
 *        v                                                      │
 *    Pending ──Picked──> Uploading ──Uploaded──> Synced         v
 *        ^                   │                               Pending
 *        ├── Transient / BadDigest (backoff) ──┤
 *        │                   ├─ Ambiguous / LocalChanged / RemoteChanged ──> Dirty
 *        │                   ├─ Unreadable / KeyInvalid / BadDigest × 3 ──> Failed
 *        │                   └─ Blocked (target stopped) ──> Pending, attempt not counted
 *     Failed ──Scanned(changed) or ManualRetry──> Dirty
 * ```
 *
 * The invariant this file owns: no transition leads from "outcome unknown" to
 * Pending or Synced without passing through Dirty, i.e. without a fresh look
 * at the bucket.
 */
package mediabackup.core

import kotlin.math.min
import kotlin.math.roundToLong

const val BAD_DIGEST_LIMIT = 3
private const val BACKOFF_BASE_MS = 30_000L
private const val BACKOFF_MAX_MS = 6 * 60 * 60 * 1000L
private const val BACKOFF_JITTER = 0.2

sealed interface FileEvent {
    data class Scanned(val local: LocalFile) : FileEvent

    data class Checked(val remote: RemoteObject?, val toleranceSec: Long) : FileEvent

    data object Startup : FileEvent

    data object Picked : FileEvent

    data class Finished(val outcome: UploadOutcome, val nowMs: Long, val jitter: Double) : FileEvent

    data object ManualRetry : FileEvent
}

/** How one upload attempt ended, as seen by the state machine. */
sealed interface UploadOutcome {
    data class Uploaded(val remote: RemoteObject) : UploadOutcome

    data object LocalChanged : UploadOutcome

    data object RemoteChanged : UploadOutcome

    data class Transient(val reason: String) : UploadOutcome

    data class BadDigest(val reason: String) : UploadOutcome

    data class Ambiguous(val reason: String) : UploadOutcome

    data class Unreadable(val reason: String) : UploadOutcome

    data class KeyInvalid(val reason: String) : UploadOutcome

    /** The target was stopped (auth, permission, cancellation); not the file's fault. */
    data class Blocked(val cause: BlockCause, val reason: String) : UploadOutcome
}

enum class BlockCause { Auth, LocationAccess, Stopped }

fun newRecord(targetId: Long, local: LocalFile): FileRecord =
    FileRecord(targetId, local.relPath, local.mediaId, local.size, local.mtimeSec, FileState.Dirty)

fun next(record: FileRecord, event: FileEvent): FileRecord =
    step(record, event).let { if (it.state == FileState.Failed) it else it.copy(failureKind = null) }

private fun step(record: FileRecord, event: FileEvent): FileRecord =
    when (event) {
        is FileEvent.Scanned -> {
            onScanned(record, event.local)
        }

        is FileEvent.Checked -> {
            onChecked(record, event.remote, event.toleranceSec)
        }

        FileEvent.Startup -> {
            if (record.state == FileState.Uploading) record.copy(state = FileState.Dirty) else record
        }

        FileEvent.Picked -> {
            record.copy(state = FileState.Uploading)
        }

        is FileEvent.Finished -> {
            onFinished(record, event)
        }

        FileEvent.ManualRetry -> {
            if (record.state == FileState.Failed) {
                record.copy(state = FileState.Dirty, attempts = 0, badDigests = 0, failureKind = null)
            } else {
                record
            }
        }
    }

private fun onScanned(record: FileRecord, local: LocalFile): FileRecord =
    if (record.sameContentAs(local)) {
        record.copy(mediaId = local.mediaId)
    } else {
        record.copy(
            mediaId = local.mediaId,
            size = local.size,
            mtimeSec = local.mtimeSec,
            state = FileState.Dirty,
            attempts = 0,
            badDigests = 0,
            nextAttemptAtMs = 0,
            lastError = null,
        )
    }

private fun onChecked(record: FileRecord, remote: RemoteObject?, toleranceSec: Long): FileRecord {
    val observed = record.copy(remote = remote)
    return when (record.state) {
        FileState.Dirty, FileState.Synced -> {
            if (matches(record, remote, toleranceSec)) {
                observed.copy(state = FileState.Synced, attempts = 0, lastError = null)
            } else {
                observed.copy(state = FileState.Pending)
            }
        }

        FileState.Pending -> {
            if (matches(
                    record,
                    remote,
                    toleranceSec,
                )
            ) {
                observed.copy(state = FileState.Synced, attempts = 0)
            } else {
                observed
            }
        }

        FileState.Uploading, FileState.Failed -> {
            observed
        }
    }
}

private fun onFinished(record: FileRecord, event: FileEvent.Finished): FileRecord =
    when (val outcome = event.outcome) {
        is UploadOutcome.Uploaded -> {
            record.copy(
                state = FileState.Synced,
                remote = outcome.remote,
                attempts = 0,
                badDigests = 0,
                lastError = null,
            )
        }

        UploadOutcome.LocalChanged -> {
            record.copy(state = FileState.Dirty, lastError = "file changed during upload")
        }

        UploadOutcome.RemoteChanged -> {
            record.copy(state = FileState.Dirty, lastError = "bucket object changed")
        }

        is UploadOutcome.Ambiguous -> {
            record.copy(state = FileState.Dirty, lastError = outcome.reason)
        }

        is UploadOutcome.Transient -> {
            retryLater(record.copy(badDigests = 0), outcome.reason, event)
        }

        is UploadOutcome.BadDigest -> {
            if (record.badDigests + 1 >= BAD_DIGEST_LIMIT) {
                record.copy(
                    state = FileState.Failed,
                    badDigests = record.badDigests + 1,
                    lastError = outcome.reason,
                    failureKind = FailureKind.Rejected,
                )
            } else {
                retryLater(record.copy(badDigests = record.badDigests + 1), outcome.reason, event)
            }
        }

        is UploadOutcome.Unreadable -> {
            record.copy(state = FileState.Failed, lastError = outcome.reason, failureKind = FailureKind.Unreadable)
        }

        is UploadOutcome.KeyInvalid -> {
            record.copy(state = FileState.Failed, lastError = outcome.reason, failureKind = FailureKind.NameTooLong)
        }

        is UploadOutcome.Blocked -> {
            record.copy(state = FileState.Pending, lastError = outcome.reason)
        }
    }

private fun retryLater(record: FileRecord, reason: String, event: FileEvent.Finished): FileRecord {
    val attempts = record.attempts + 1
    return record.copy(
        state = FileState.Pending,
        attempts = attempts,
        nextAttemptAtMs = event.nowMs + backoffMs(attempts, event.jitter),
        lastError = reason,
    )
}

/** `min(30 s · 2^(attempts−1), 6 h)` scaled by ±20 % jitter; `jitter` is uniform in [0, 1). */
fun backoffMs(attempts: Int, jitter: Double): Long {
    val exponential = BACKOFF_BASE_MS shl min(attempts - 1, 20).coerceAtLeast(0)
    val capped = min(exponential, BACKOFF_MAX_MS)
    return (capped * (1 - BACKOFF_JITTER + 2 * BACKOFF_JITTER * jitter)).roundToLong()
}
