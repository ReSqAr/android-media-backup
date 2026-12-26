package mediabackup.core

import mediabackup.core.FileState.Dirty
import mediabackup.core.FileState.Failed
import mediabackup.core.FileState.Pending
import mediabackup.core.FileState.Synced
import mediabackup.core.FileState.Uploading
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class TransitionsTest {
    private val base = FileRecord(1, "a.jpg", 7, 100, 1_000, Dirty)
    private val matching = RemoteObject("k", 100, 2_000, "e")
    private val stale = RemoteObject("k", 100, 500, "e")

    private fun FileRecord.on(event: FileEvent) = next(this, event)

    private fun finished(outcome: UploadOutcome) = FileEvent.Finished(outcome, nowMs = 0, jitter = 0.5)

    @Test
    fun `checking a dirty file`() {
        assertEquals(Synced, base.on(FileEvent.Checked(matching, 2)).state)
        assertEquals(Pending, base.on(FileEvent.Checked(null, 2)).state)
        assertEquals(Pending, base.on(FileEvent.Checked(stale, 2)).state)
    }

    @Test
    fun `a synced file whose object vanished is pending again`() {
        val synced = base.copy(state = Synced, remote = matching)
        assertEquals(Pending, synced.on(FileEvent.Checked(null, 2)).state)
        assertEquals(Synced, synced.on(FileEvent.Checked(matching, 2)).state)
    }

    @Test
    fun `a changed file becomes dirty from any state, an unchanged one keeps its state`() {
        val changed = LocalFile(7, "a.jpg", 101, 1_000)
        for (state in FileState.entries) {
            assertEquals(Dirty, base.copy(state = state).on(FileEvent.Scanned(changed)).state)
            assertEquals(state, base.copy(state = state).on(FileEvent.Scanned(changed.copy(size = 100))).state)
        }
    }

    @Test
    fun `startup turns only uploading into dirty`() {
        for (state in FileState.entries) {
            val expected = if (state == Uploading) Dirty else state
            assertEquals(expected, base.copy(state = state).on(FileEvent.Startup).state)
        }
    }

    @Test
    fun `upload outcomes`() {
        val uploading = base.copy(state = Uploading)
        val cases =
            mapOf(
                UploadOutcome.Uploaded(matching) to Synced,
                UploadOutcome.LocalChanged to Dirty,
                UploadOutcome.RemoteChanged to Dirty,
                UploadOutcome.Ambiguous("x") to Dirty,
                UploadOutcome.Transient("x") to Pending,
                UploadOutcome.BadDigest("x") to Pending,
                UploadOutcome.Unreadable("x") to Failed,
                UploadOutcome.KeyInvalid("x") to Failed,
                UploadOutcome.Blocked(BlockCause.Auth, "x") to Pending,
            )
        for ((outcome, expected) in cases) {
            assertEquals(expected, uploading.on(finished(outcome)).state, outcome.toString())
        }
    }

    @Test
    fun `transient failures back off and count attempts, blocked ones do not`() {
        val uploading = base.copy(state = Uploading, attempts = 1)
        val retried = uploading.on(FileEvent.Finished(UploadOutcome.Transient("x"), nowMs = 1_000, jitter = 0.5))
        assertEquals(2, retried.attempts)
        assertEquals(61_000, retried.nextAttemptAtMs)
        assertEquals(1, uploading.on(finished(UploadOutcome.Blocked(BlockCause.Stopped, "x"))).attempts)
    }

    @Test
    fun `only consecutive bad digests fail the file`() {
        val third = base.copy(state = Uploading, badDigests = BAD_DIGEST_LIMIT - 1)
        assertEquals(Failed, third.on(finished(UploadOutcome.BadDigest("x"))).state)
        val afterTransients = base.copy(state = Uploading, attempts = 5)
        assertEquals(Pending, afterTransients.on(finished(UploadOutcome.BadDigest("x"))).state)
    }

    @Test
    fun `manual retry revives only failed files`() {
        assertEquals(Dirty, base.copy(state = Failed, attempts = 3).on(FileEvent.ManualRetry).state)
        assertEquals(Pending, base.copy(state = Pending).on(FileEvent.ManualRetry).state)
    }
}
