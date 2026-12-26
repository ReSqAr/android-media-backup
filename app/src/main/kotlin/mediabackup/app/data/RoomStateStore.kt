/*
 * The core's [StateStore] and [EventSink] on Room: a mapping layer only, no
 * decisions. Rows ↔ core records; `state` is stored as the enum name.
 */
package mediabackup.app.data

import mediabackup.core.CompletedPart
import mediabackup.core.EventSink
import mediabackup.core.FailureKind
import mediabackup.core.FileRecord
import mediabackup.core.FileState
import mediabackup.core.Level
import mediabackup.core.RemoteObject
import mediabackup.core.StateStore
import mediabackup.core.TargetMeta
import mediabackup.core.UploadSession

private const val EVENT_RETENTION_MS = 30L * 24 * 60 * 60 * 1000
private const val EVENT_KEEP = 20_000

class RoomStateStore(private val db: BackupDatabase) : StateStore {
    private val dao = db.dao()

    override fun meta(targetId: Long) = dao.meta(targetId)?.toCore() ?: TargetMeta(targetId)

    override fun putMeta(meta: TargetMeta) = dao.upsertMeta(meta.toEntity())

    override fun file(targetId: Long, relPath: String) = dao.file(targetId, relPath)?.toCore()

    override fun files(targetId: Long) = dao.files(targetId).map { it.toCore() }

    override fun fileCount(targetId: Long) = dao.fileCount(targetId)

    override fun put(record: FileRecord) = dao.upsertFile(record.toEntity())

    override fun delete(targetId: Long, relPath: String) = dao.deleteFile(targetId, relPath)

    override fun nextPending(targetId: Long, nowMs: Long) = dao.nextPending(targetId, nowMs)?.toCore()

    override fun session(targetId: Long, relPath: String) =
        dao.session(targetId, relPath)?.toCore(dao.parts(targetId, relPath))

    override fun sessions(targetId: Long) = dao.sessions(targetId).map { it.toCore(dao.parts(targetId, it.relPath)) }

    override fun putSession(session: UploadSession) =
        db.runInTransaction {
            dao.upsertSession(session.toEntity())
            session.parts.forEach { dao.upsertPart(PartEntity(session.targetId, session.relPath, it.number, it.etag)) }
        }

    override fun addPart(targetId: Long, relPath: String, part: CompletedPart) =
        dao.upsertPart(PartEntity(targetId, relPath, part.number, part.etag))

    override fun deleteSession(targetId: Long, relPath: String) =
        db.runInTransaction {
            dao.deleteParts(targetId, relPath)
            dao.deleteSessionRow(targetId, relPath)
        }

    override fun <T> transaction(block: () -> T): T = db.runInTransaction<T>(block)

    /** Forget everything known about a target, e.g. after its prefix changed. */
    fun reset(targetId: Long) =
        db.runInTransaction {
            dao.deleteAllFiles(targetId)
            dao.deleteAllParts(targetId)
            dao.deleteAllSessions(targetId)
            dao.upsertMeta(TargetMeta(targetId).toEntity())
        }
}

class RoomEvents(private val dao: BackupDao, private val now: () -> Long = System::currentTimeMillis) : EventSink {
    private var sincePrune = 0

    override fun emit(level: Level, kind: String, message: String) {
        dao.insertEvent(EventEntity(ts = now(), level = level.name, kind = kind, message = message))
        android.util.Log.println(level.priority(), "MediaBackup", "$kind $message")
        if (++sincePrune >= 100) {
            sincePrune = 0
            dao.pruneEvents(now() - EVENT_RETENTION_MS, EVENT_KEEP)
        }
    }

    private fun Level.priority() =
        when (this) {
            Level.Info -> android.util.Log.INFO
            Level.Warn -> android.util.Log.WARN
            Level.Error -> android.util.Log.ERROR
        }
}

fun FileEntity.toCore() =
    FileRecord(
        targetId = targetId,
        relPath = relPath,
        mediaId = mediaId,
        size = size,
        mtimeSec = mtimeSec,
        state = FileState.valueOf(state),
        remote =
            remoteKey?.let {
                RemoteObject(it, remoteSize!!, remoteLastModifiedSec!!, remoteEtag!!)
            },
        attempts = attempts,
        badDigests = badDigests,
        nextAttemptAtMs = nextAttemptAtMs,
        lastError = lastError,
        failureKind = failureKind?.let { FailureKind.valueOf(it) },
    )

fun FileRecord.toEntity() =
    FileEntity(
        targetId = targetId,
        relPath = relPath,
        mediaId = mediaId,
        size = size,
        mtimeSec = mtimeSec,
        state = state.name,
        remoteKey = remote?.key,
        remoteSize = remote?.size,
        remoteLastModifiedSec = remote?.lastModifiedSec,
        remoteEtag = remote?.etag,
        attempts = attempts,
        badDigests = badDigests,
        nextAttemptAtMs = nextAttemptAtMs,
        lastError = lastError,
        failureKind = failureKind?.name,
    )

private fun SessionEntity.toCore(parts: List<PartEntity>) =
    UploadSession(
        targetId,
        relPath,
        key,
        uploadId,
        size,
        mtimeSec,
        partSize,
        createdAtMs,
        parts.map { CompletedPart(it.number, it.etag) },
    )

private fun UploadSession.toEntity() =
    SessionEntity(targetId, relPath, key, uploadId, size, mtimeSec, partSize, createdAtMs)

fun MetaEntity.toCore() =
    TargetMeta(
        targetId,
        lastFullReconcileMs,
        lastOrphanCleanupMs,
        lastDrainSuccessMs,
        breakerOpenUntilMs,
        consecutiveTransientFailures,
        authFailed,
        locationAccessDenied,
        clockSkewSec,
        uploadBytesPerSec,
        lastUploadMs,
        scanVersion,
        scanGeneration,
        lastFullScanMs,
    )

private fun TargetMeta.toEntity() =
    MetaEntity(
        targetId,
        lastFullReconcileMs,
        lastOrphanCleanupMs,
        lastDrainSuccessMs,
        breakerOpenUntilMs,
        consecutiveTransientFailures,
        authFailed,
        locationAccessDenied,
        clockSkewSec,
        uploadBytesPerSec,
        lastUploadMs,
        scanVersion,
        scanGeneration,
        lastFullScanMs,
    )
