/*
 * The core's only contact with the world (design §5.1). Adapters live in `:app`
 * (MediaStore, Room) and `:s3`; tests use the fakes in `testFixtures`.
 *
 * All ports are blocking; the Android shell runs the core on a background thread.
 */
package mediabackup.core

import java.io.Closeable

/** Where a scan left off: the media database's version and its change counter ("generation"). */
data class ScanCursor(val version: String, val generation: Long)

interface MediaSource {
    /** Every current (non-pending, non-trashed) media file below `target.folder`. */
    fun scan(target: Target): Sequence<LocalFile>

    /** The current position; take it *before* reading, so changes made meanwhile show up next time. */
    fun cursor(): ScanCursor

    /**
     * Files below `target.folder` added or changed after [since]; null when [since] belongs to
     * another database version (rebuilt index), which only a full [scan] can answer.
     */
    fun changedSince(target: Target, since: ScanCursor): List<LocalFile>?

    /** How many files [scan] would return, without reading them. */
    fun count(target: Target): Int

    /** Fresh metadata for one file, or null when it no longer exists. */
    fun stat(target: Target, mediaId: Long): LocalFile?

    /**
     * Opens the *original* bytes. Implementations must never fall back to a
     * redacted read path; without location access they throw [LocationAccessDenied].
     */
    fun open(target: Target, mediaId: Long): RandomAccessSource
}

interface RandomAccessSource : Closeable {
    /** Reads up to `length` bytes at file `position` into `buffer` from index `offset`; returns bytes read, −1 at end. */
    fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int
}

class LocationAccessDenied(message: String) : Exception(message)

/** A request body: `length` bytes of `bytes`, with digests computed once by the caller. */
class Body(val bytes: ByteArray, val length: Int, val md5: ByteArray, val sha256: ByteArray)

data class PendingUpload(val key: String, val uploadId: String, val initiatedMs: Long)

/**
 * How far the current file's upload has got: bytes the bucket has confirmed
 * (whole parts, also those resumed from an earlier run; 0 before a single PUT)
 * out of the file size.
 * For display only; never used to decide anything.
 */
fun interface UploadProgress {
    fun confirmed(relPath: String, bytes: Long, total: Long)

    companion object {
        val None = UploadProgress { _, _, _ -> }
    }
}

interface ObjectStore {
    fun head(key: String): RemoteObject?

    fun list(prefix: String): Sequence<RemoteObject>

    /** The "folders" directly under [prefix] (common prefixes for delimiter `/`), each ending in `/`. */
    fun listFolders(prefix: String): List<String>

    fun put(key: String, body: Body): String

    fun createMultipart(key: String): String

    fun uploadPart(key: String, uploadId: String, number: Int, body: Body): String

    fun complete(key: String, uploadId: String, parts: List<CompletedPart>): String

    fun abort(key: String, uploadId: String)

    fun listMultipartUploads(prefix: String): Sequence<PendingUpload>

    fun copy(from: String, to: String, ifMatch: String)

    /** The server's clock (from the `Date` header of a cheap request), epoch ms. */
    fun serverTimeMs(): Long
}

/** Errors crossing the [ObjectStore] port; classification into outcomes happens in the core. */
sealed class StoreException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** No usable response (connection, timeout, TLS). The request may or may not have taken effect. */
    class Transport(message: String, cause: Throwable? = null) : StoreException(message, cause)

    /** 5xx, 429, SlowDown: the request did not take effect. */
    class Server(message: String) : StoreException(message)

    open class Auth(message: String) : StoreException(message)

    /** The bucket does not exist; handled like [Auth] (nothing works until setup changes). */
    class NoSuchBucket(message: String) : Auth(message)

    class BadDigest(message: String) : StoreException(message)

    class NoSuchUpload(message: String) : StoreException(message)

    class PreconditionFailed(message: String) : StoreException(message)

    /** Any other 4xx: a bug or an unsupported request, not worth retrying soon. */
    class Rejected(message: String) : StoreException(message)
}

interface StateStore {
    fun meta(targetId: Long): TargetMeta

    fun putMeta(meta: TargetMeta)

    fun file(targetId: Long, relPath: String): FileRecord?

    fun files(targetId: Long): List<FileRecord>

    fun fileCount(targetId: Long): Int

    fun put(record: FileRecord)

    fun delete(targetId: Long, relPath: String)

    /** Pending and due, newest mtime first. */
    fun nextPending(targetId: Long, nowMs: Long): FileRecord?

    fun session(targetId: Long, relPath: String): UploadSession?

    fun sessions(targetId: Long): List<UploadSession>

    fun putSession(session: UploadSession)

    fun addPart(targetId: Long, relPath: String, part: CompletedPart)

    fun deleteSession(targetId: Long, relPath: String)

    fun <T> transaction(block: () -> T): T
}

fun interface Clock {
    fun nowMs(): Long
}

enum class Level { Info, Warn, Error }

fun interface EventSink {
    fun emit(level: Level, kind: String, message: String)
}
