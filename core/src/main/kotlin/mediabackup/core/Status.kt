/*
 * What the home screen says, derived from facts (design §8.4, mockups rev 2).
 * The headline is the number of files NOT in the bucket yet; zero turns into
 * "everything is backed up".
 *
 * ```text
 *   homeStatus = NeedsYou(attention)     a notifying attention state exists
 *              | Complete                nothing missing
 *              | Paused | Waiting(gate)  missing, held back
 *              | Uploading(eta)          missing, a drain is running
 *              | Queued                  missing, a drain will start
 *
 *   eta = missing bytes / measured upload rate      (unknown until measured)
 *   rate ← ewma(bytes / (end − start) of each upload, α = 0.2), HEAD included
 * ```
 *
 * Failed files are grouped by why they failed ([FailureKind]) so the failed
 * page can filter, and [retryAll] moves a whole group back to Pending at once.
 */
package mediabackup.core

private const val RATE_ALPHA = 0.2

sealed interface HomeStatus {
    val missing: Tally

    data class Complete(val backedUp: Tally, val lastUploadMs: Long) : HomeStatus {
        override val missing get() = Tally()
    }

    data class NeedsYou(val attention: Attention, override val missing: Tally) : HomeStatus

    data class Paused(override val missing: Tally) : HomeStatus

    data class Waiting(val reason: String, override val missing: Tally) : HomeStatus

    data class Uploading(override val missing: Tally, val etaSec: Long?) : HomeStatus

    data class Queued(override val missing: Tally) : HomeStatus
}

fun homeStatus(summary: Summary, attention: List<Attention>, meta: TargetMeta, draining: Boolean): HomeStatus {
    val missing =
        listOf(FileState.Pending, FileState.Dirty, FileState.Uploading, FileState.Failed)
            .map { summary[it] }
            .fold(Tally()) { a, b -> Tally(a.files + b.files, a.bytes + b.bytes) }
    val urgent = attention.firstOrNull { it.notifies && it !is Attention.Stale && it !is Attention.FailedFiles }
    return when {
        urgent != null -> {
            HomeStatus.NeedsYou(urgent, missing)
        }

        missing.files == 0 -> {
            HomeStatus.Complete(summary[FileState.Synced], meta.lastUploadMs)
        }

        attention.any { it is Attention.Paused } -> {
            HomeStatus.Paused(missing)
        }

        draining -> {
            HomeStatus.Uploading(missing, eta(missing.bytes, meta.uploadBytesPerSec))
        }

        else -> {
            attention
                .firstNotNullOfOrNull { (it as? Attention.GateBlocking)?.reason }
                ?.let { HomeStatus.Waiting(it, missing) }
                ?: HomeStatus.Queued(missing)
        }
    }
}

fun eta(bytes: Long, bytesPerSec: Long): Long? = if (bytesPerSec <= 0) null else bytes / bytesPerSec

fun updatedRate(previous: Long, bytes: Long, elapsedMs: Long): Long {
    val sample = bytes * 1000 / maxOf(elapsedMs, 1)
    return if (previous <= 0) sample else (RATE_ALPHA * sample + (1 - RATE_ALPHA) * previous).toLong()
}

enum class FailureKind { Unreadable, Rejected, NameTooLong }

/** Moves the failed files (of one kind, or all) back to Pending. Returns how many. */
fun retryAll(state: StateStore, targetId: Long, kind: FailureKind? = null): Int =
    state.transaction {
        val failed =
            state.files(targetId).filter { it.state == FileState.Failed && (kind == null || it.failureKind == kind) }
        failed.forEach { state.put(next(it, FileEvent.ManualRetry)) }
        failed.size
    }
