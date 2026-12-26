/*
 * Domain vocabulary shared by every part of the core (design §5).
 *
 * - A **target** mirrors one MediaStore folder to one bucket prefix.
 * - A **local file** is what MediaStore reports; `mtimeSec` is `DATE_MODIFIED`.
 * - A **remote object** is what the bucket reports. `lastModifiedSec` is always
 *   truncated to whole seconds (listings carry ms, HEAD only s) and is never used
 *   as an identity; the ETag is.
 * - A **file record** is the cached verdict about one local file. `Synced` means
 *   "matched the bucket when last checked", never "is uploaded".
 */
package mediabackup.core

data class Target(
    val id: Long,
    /** MediaStore `RELATIVE_PATH` of the source folder, e.g. `DCIM/Camera/`. */
    val folder: String,
    /** Literal key prefix, e.g. `phones/pixel11/camera/`. */
    val prefix: String,
)

data class LocalFile(
    val mediaId: Long,
    /** Path below the target folder, NFC-normalised, e.g. `PXL_1.jpg`. */
    val relPath: String,
    val size: Long,
    val mtimeSec: Long,
)

data class RemoteObject(
    val key: String,
    val size: Long,
    val lastModifiedSec: Long,
    val etag: String,
)

enum class FileState { Dirty, Pending, Uploading, Synced, Failed }

data class FileRecord(
    val targetId: Long,
    val relPath: String,
    val mediaId: Long,
    val size: Long,
    val mtimeSec: Long,
    val state: FileState,
    /** Last observation of the object at this file's key; null = absent or never looked. */
    val remote: RemoteObject? = null,
    /** Consecutive failed upload attempts; reset when the file changes or syncs. */
    val attempts: Int = 0,
    /** Consecutive `BadDigest` rejections; [BAD_DIGEST_LIMIT] of them in a row fail the file. */
    val badDigests: Int = 0,
    val nextAttemptAtMs: Long = 0,
    val lastError: String? = null,
    /** Why the file is [FileState.Failed]; null in every other state. */
    val failureKind: FailureKind? = null,
) {
    fun sameContentAs(local: LocalFile): Boolean = size == local.size && mtimeSec == local.mtimeSec
}

/** Persistent, per-target bookkeeping that is not about a single file. */
data class TargetMeta(
    val targetId: Long,
    val lastFullReconcileMs: Long = 0,
    val lastOrphanCleanupMs: Long = 0,
    val lastDrainSuccessMs: Long = 0,
    val breakerOpenUntilMs: Long = 0,
    val consecutiveTransientFailures: Int = 0,
    val authFailed: Boolean = false,
    val locationAccessDenied: Boolean = false,
    val clockSkewSec: Long = 0,
    /** Measured upload rate, see [updatedRate]; 0 until the first upload. */
    val uploadBytesPerSec: Long = 0,
    val lastUploadMs: Long = 0,
    /** Where the last scan left off, see [ScanCursor]. */
    val scanVersion: String = "",
    val scanGeneration: Long = 0,
    val lastFullScanMs: Long = 0,
)

/** In-flight multipart upload of one file, so a later run can resume it. */
data class UploadSession(
    val targetId: Long,
    val relPath: String,
    val key: String,
    val uploadId: String,
    val size: Long,
    val mtimeSec: Long,
    val partSize: Int,
    val createdAtMs: Long,
    val parts: List<CompletedPart> = emptyList(),
)

data class CompletedPart(val number: Int, val etag: String)
