/*
 * One worker run for one target (design §6.2): bring the status table up to
 * date, then upload Pending files newest first until nothing is due or
 * something says stop.
 *
 * ```text
 *   startup       Uploading → Dirty                (a previous run died mid-upload)
 *   checkClock    server Date − local clock → meta.clockSkewSec
 *   scan          MediaStore → Scanned events; rows of vanished files deleted
 *   resolve       full listing if a reconcile is due or Dirty > headResolveLimit, else HEAD per Dirty
 *   orphans       daily: abort our multipart uploads that are no longer live (see [isLive]),
 *                 and other tools' only once older than orphanMaxAge (they may still be running)
 *   loop          stop?  (cancelled | gate | breaker)  → Stopped
 *                 every dirtyCheckInterval: HEAD per Dirty (interrupted uploads), errors leave it Dirty
 *                 next Pending due → Picked → upload → Finished → breaker bookkeeping
 *                 LocalChanged → re-stat now: the row takes the file's new size and date, or goes
 *                                with the file (never retried against a stale row)
 *                 none due → one rescan (photos taken during the run) → else end
 * ```
 *
 * All branching on outcomes lives here; [Uploader] and the transition function
 * are straight-line. A run is safe to kill at any point: the next run's
 * startup step turns the interrupted file Dirty, and Dirty is checked against
 * the bucket before anything is uploaded again.
 */
package mediabackup.core

enum class Mode { Background, BackUpNow }

/** Supplied by the Android shell: why the gates forbid uploading now, or null. */
fun interface Conditions {
    fun blockingGate(mode: Mode): String?
}

/** Supplied by the Android shell: why the run must end now (worker stopped), or null. */
fun interface Cancellation {
    fun cancelledReason(): String?
}

sealed interface DrainResult {
    /** Nothing Dirty or Pending is left. */
    data object Drained : DrainResult

    /** Pending files are all backing off; the earliest is due at [atMs]. */
    data class RetryAt(val atMs: Long) : DrainResult

    data class Stopped(val reason: String) : DrainResult

    data class Blocked(val cause: BlockCause, val reason: String) : DrainResult
}

data class DrainPolicy(
    val fullReconcileIntervalMs: Long = DAY_MS,
    val orphanCleanupIntervalMs: Long = DAY_MS,
    val orphanMaxAgeMs: Long = 7 * DAY_MS,
    val headResolveLimit: Int = 200,
    val breakerThreshold: Int = 5,
    val breakerCooldownMs: Long = 15 * 60 * 1000L,
    val fullScanIntervalMs: Long = 6 * 60 * 60 * 1000L,
    /** How often a long run re-checks files whose upload was cut off, so they don't wait for the end. */
    val dirtyCheckIntervalMs: Long = 5 * 60 * 1000L,
)

const val DAY_MS = 24 * 60 * 60 * 1000L

class Drainer(
    private val media: MediaSource,
    private val store: ObjectStore,
    private val state: StateStore,
    private val clock: Clock,
    private val events: EventSink,
    private val policy: DrainPolicy = DrainPolicy(),
    private val random: () -> Double = Math::random,
    progress: UploadProgress = UploadProgress.None,
) {
    private val uploader = Uploader(store, media, state, clock, events, progress)

    fun drain(target: Target, mode: Mode, conditions: Conditions, cancellation: Cancellation): DrainResult {
        val now = clock.nowMs()
        if (state.meta(target.id).breakerOpenUntilMs > now) {
            return DrainResult.Stopped("too many failures, pausing until ${state.meta(target.id).breakerOpenUntilMs}")
        }
        return try {
            prepare(target)
            uploadLoop(target, mode, conditions, cancellation)
        } catch (e: StoreException.Auth) {
            blocked(target, BlockCause.Auth, e.message ?: "authentication failed")
        } catch (e: StoreException) {
            // Counted like a failed upload, so an outage ends in the breaker's pause, not a retry a minute.
            if (recordTransient(
                    target,
                )
            ) {
                breakerOpen(target)
            } else {
                DrainResult.Stopped("bucket unreachable: ${e.message}")
            }
        }
    }

    private fun prepare(target: Target) {
        startup(target)
        checkClock(target)
        scan(target)
        val meta = state.meta(target.id)
        val dirty = state.files(target.id).count { it.state == FileState.Dirty }
        if (clock.nowMs() - meta.lastFullReconcileMs >= policy.fullReconcileIntervalMs ||
            dirty > policy.headResolveLimit
        ) {
            reconcileByListing(target)
        } else {
            resolveDirtyByHead(target)
        }
        if (clock.nowMs() - meta.lastOrphanCleanupMs >= policy.orphanCleanupIntervalMs) abortOrphans(target)
        updateMeta(target) { it.copy(authFailed = false) }
    }

    private fun uploadLoop(
        target: Target,
        mode: Mode,
        conditions: Conditions,
        cancellation: Cancellation,
    ): DrainResult {
        val stopReason = { cancellation.cancelledReason() ?: conditions.blockingGate(mode) }
        var rescanned = false
        var lastDirtyCheckMs = clock.nowMs()
        while (true) {
            stopReason()?.let { return DrainResult.Stopped(it) }
            if (clock.nowMs() - lastDirtyCheckMs >= policy.dirtyCheckIntervalMs) {
                lastDirtyCheckMs = clock.nowMs()
                recheckDirty(target)
            }
            val record = state.nextPending(target.id, clock.nowMs())
            if (record == null) {
                if (rescanned) return finish(target)
                rescanned = true
                scan(target)
                resolveDirtyByHead(target)
                continue
            }
            rescanned = false
            state.put(next(record, FileEvent.Picked))
            val startedMs = clock.nowMs()
            val outcome = uploader.upload(target, record, stopReason)
            state.put(next(record, FileEvent.Finished(outcome, clock.nowMs(), random())))
            log(target, record, outcome)
            when (outcome) {
                is UploadOutcome.Uploaded -> {
                    val now = clock.nowMs()
                    updateMeta(target) {
                        it.copy(
                            consecutiveTransientFailures = 0,
                            uploadBytesPerSec = updatedRate(it.uploadBytesPerSec, record.size, now - startedMs),
                            lastUploadMs = now,
                        )
                    }
                }

                is UploadOutcome.Transient -> {
                    if (recordTransient(target)) return breakerOpen(target)
                }

                UploadOutcome.LocalChanged -> {
                    refresh(target, record)
                }

                is UploadOutcome.Blocked -> {
                    return when (outcome.cause) {
                        BlockCause.Stopped -> DrainResult.Stopped(outcome.reason)
                        else -> blocked(target, outcome.cause, outcome.reason)
                    }
                }

                else -> {
                    Unit
                }
            }
        }
    }

    private fun finish(target: Target): DrainResult {
        val open = state.files(target.id).filter { it.state == FileState.Pending || it.state == FileState.Dirty }
        if (open.isEmpty()) {
            updateMeta(target) { it.copy(lastDrainSuccessMs = clock.nowMs(), consecutiveTransientFailures = 0) }
            events.emit(Level.Info, "drain", "all files synced")
            return DrainResult.Drained
        }
        return DrainResult.RetryAt(open.minOf { it.nextAttemptAtMs })
    }

    /**
     * The file changed under the upload. Its row takes the new size and date now, or goes with
     * the file: a scan may not report the change again, and a row that keeps the old values
     * would be picked, found changed and re-checked without end.
     */
    private fun refresh(target: Target, record: FileRecord) {
        val current = media.stat(target, record.mediaId)?.takeIf { it.relPath == record.relPath }
        if (current == null) {
            state.delete(target.id, record.relPath)
            state.deleteSession(target.id, record.relPath)
            return
        }
        state.file(target.id, record.relPath)?.let { state.put(next(it, FileEvent.Scanned(current))) }
    }

    private fun startup(target: Target) {
        state.transaction {
            for (record in state.files(target.id)) {
                if (record.state == FileState.Uploading) state.put(next(record, FileEvent.Startup))
            }
        }
        updateMeta(target) { it.copy(locationAccessDenied = false) }
    }

    private fun checkClock(target: Target) {
        val skewSec = (store.serverTimeMs() - clock.nowMs()) / 1000
        updateMeta(target) { it.copy(clockSkewSec = skewSec) }
    }

    /**
     * Brings the file table up to date with the camera folder.
     *
     * ```text
     *   changed = media.changedSince(last cursor)        only rows added/edited since
     *   upsert changed
     *   if rows(table) == rows(folder): done             nothing deleted or renamed
     *   else / every 6 h / unknown cursor: full scan     reads every row, drops the gone
     * ```
     *
     * Reads metadata (name, size, date) only, never file contents.
     */
    fun scan(target: Target) {
        val meta = state.meta(target.id)
        val cursor = media.cursor()
        val now = clock.nowMs()
        val incremental =
            meta.scanVersion == cursor.version &&
                now - meta.lastFullScanMs < policy.fullScanIntervalMs
        val changed =
            if (incremental) media.changedSince(target, ScanCursor(meta.scanVersion, meta.scanGeneration)) else null
        if (changed != null) {
            state.transaction { changed.forEach { upsert(target, it) } }
            if (state.fileCount(target.id) == media.count(target)) {
                updateMeta(target) { it.copy(scanGeneration = cursor.generation) }
                return
            }
        }
        fullScan(target)
        updateMeta(target) {
            it.copy(scanVersion = cursor.version, scanGeneration = cursor.generation, lastFullScanMs = now)
        }
    }

    private fun upsert(target: Target, local: LocalFile) {
        val existing = state.file(target.id, local.relPath)
        val updated = existing?.let { next(it, FileEvent.Scanned(local)) } ?: newRecord(target.id, local)
        if (updated != existing) state.put(updated)
    }

    /** Full scan: every MediaStore row is offered to the state machine; rows without a file are dropped. */
    private fun fullScan(target: Target) {
        state.transaction {
            val seen = HashSet<String>()
            for (local in media.scan(target)) {
                seen += local.relPath
                upsert(target, local)
            }
            for (record in state.files(target.id)) {
                if (record.relPath in seen) continue
                state.delete(target.id, record.relPath)
                state.deleteSession(target.id, record.relPath)
            }
        }
    }

    private fun resolveDirtyByHead(target: Target) {
        for (record in state.files(target.id)) {
            if (record.state != FileState.Dirty) continue
            val remote = store.head(Keys.objectKey(target, record.relPath))
            state.put(next(record, FileEvent.Checked(remote, tolerance(target))))
        }
    }

    /**
     * The in-run variant of [resolveDirtyByHead]: the connection that just cut an upload
     * off may still be flaky, so a failed HEAD leaves that file Dirty for the next check
     * instead of ending the run. Auth errors still end it.
     */
    private fun recheckDirty(target: Target) {
        for (record in state.files(target.id)) {
            if (record.state != FileState.Dirty) continue
            val remote =
                try {
                    store.head(Keys.objectKey(target, record.relPath))
                } catch (e: StoreException.Auth) {
                    throw e
                } catch (_: StoreException) {
                    continue
                }
            state.put(next(record, FileEvent.Checked(remote, tolerance(target))))
        }
    }

    /** Full reconcile: one listing of the prefix re-derives every row (design §6.1). */
    fun reconcileByListing(target: Target) {
        val remote = HashMap<String, RemoteObject>()
        for (obj in store.list(target.prefix)) remote[obj.key] = obj
        val tolerance = tolerance(target)
        state.transaction {
            for (record in state.files(target.id)) {
                val observed = remote[Keys.objectKey(target, record.relPath)]
                val updated = next(record, FileEvent.Checked(observed, tolerance))
                if (updated != record) state.put(updated)
            }
        }
        updateMeta(target) { it.copy(lastFullReconcileMs = clock.nowMs()) }
        events.emit(Level.Info, "reconcile", "listed ${remote.size} objects under '${target.prefix}'")
    }

    /**
     * A session is live while it can still be resumed: younger than the orphan age,
     * and its file still exists unchanged and still needs uploading.
     */
    private fun isLive(session: UploadSession, now: Long): Boolean {
        val record = state.file(session.targetId, session.relPath) ?: return false
        return now - session.createdAtMs < policy.orphanMaxAgeMs &&
            record.size == session.size &&
            record.mtimeSec == session.mtimeSec &&
            record.state != FileState.Synced
    }

    private fun abortOrphans(target: Target) {
        val sessions = state.sessions(target.id).associateBy { it.uploadId }
        val now = clock.nowMs()
        for (upload in store.listMultipartUploads(target.prefix)) {
            val session = sessions[upload.uploadId]
            if (session != null && isLive(session, now)) continue
            // Not ours: another tool may be uploading into the same prefix right now.
            if (session == null && now - upload.initiatedMs < policy.orphanMaxAgeMs) continue
            runCatching { store.abort(upload.key, upload.uploadId) }
                .onSuccess { events.emit(Level.Info, "orphan", "aborted ${upload.key} (${upload.uploadId})") }
            if (session != null) state.deleteSession(target.id, session.relPath)
        }
        updateMeta(target) { it.copy(lastOrphanCleanupMs = now) }
    }

    /** Returns true when this failure opens the breaker. */
    private fun recordTransient(target: Target): Boolean {
        val failures = state.meta(target.id).consecutiveTransientFailures + 1
        updateMeta(target) { it.copy(consecutiveTransientFailures = failures) }
        return failures >= policy.breakerThreshold
    }

    private fun breakerOpen(target: Target): DrainResult {
        val until = clock.nowMs() + policy.breakerCooldownMs
        // Half-open after the cooldown: one more failure reopens it immediately.
        updateMeta(target) {
            it.copy(breakerOpenUntilMs = until, consecutiveTransientFailures = policy.breakerThreshold - 1)
        }
        events.emit(Level.Warn, "breaker", "${policy.breakerThreshold} failures in a row, pausing uploads")
        return DrainResult.Stopped("too many failures, pausing until $until")
    }

    private fun blocked(target: Target, cause: BlockCause, reason: String): DrainResult {
        updateMeta(target) {
            when (cause) {
                BlockCause.Auth -> it.copy(authFailed = true)
                BlockCause.LocationAccess -> it.copy(locationAccessDenied = true)
                BlockCause.Stopped -> it
            }
        }
        events.emit(Level.Error, "blocked", reason)
        return DrainResult.Blocked(cause, reason)
    }

    private fun log(target: Target, record: FileRecord, outcome: UploadOutcome) {
        val key = Keys.objectKey(target, record.relPath)
        when (outcome) {
            is UploadOutcome.Uploaded -> events.emit(Level.Info, "upload", "$key (${record.size} B)")
            is UploadOutcome.Blocked -> Unit
            else -> events.emit(Level.Warn, "upload", "$key: $outcome")
        }
    }

    private fun tolerance(target: Target) = toleranceSec(state.meta(target.id).clockSkewSec)

    private fun updateMeta(target: Target, change: (TargetMeta) -> TargetMeta) {
        state.putMeta(change(state.meta(target.id)))
    }
}
