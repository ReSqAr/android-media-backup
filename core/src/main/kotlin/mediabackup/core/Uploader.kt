/*
 * Uploads one file and reports how it went (design §6.3, §6.4).
 *
 * ```text
 *   re-stat ── changed ──> LocalChanged
 *   archive?   bucket holds a non-matching object → copy(key → archive, If-Match etag)
 *   size <= partSize ? PUT (Content-MD5) : multipart (resume session, Content-MD5 per part,
 *                                                     re-stat before Complete)
 *   every ETag the bucket answers must equal what we computed:
 *     PUT, part   etag == md5(body)                      else BadDigest
 *     Complete    etag == md5(part md5s) + "-" + parts   else BadDigest
 *   HEAD ── missing / size differs ──> Ambiguous;  ETag differs ──> BadDigest
 *   Uploaded(remote)
 *
 * A file is Synced only on that last line: a 200 alone, or an object that is
 * merely there, is never taken as proof that our bytes arrived.
 * ```
 *
 * Every error is turned into an [UploadOutcome] in [classify], the one place
 * that knows which failures leave the result unknown: a transport error while a
 * PUT or a Complete is in flight may have taken effect (Ambiguous → Dirty), one
 * during a part or a copy has not (Transient).
 *
 * Memory: one reusable part buffer; parts are re-read by offset on retry.
 */
package mediabackup.core

import java.io.IOException
import java.security.MessageDigest

const val MIN_PART_SIZE = 8 * 1024 * 1024
const val MAX_PARTS = 10_000

fun partSizeFor(size: Long): Int = maxOf(MIN_PART_SIZE.toLong(), (size + MAX_PARTS - 1) / MAX_PARTS).toInt()

class Uploader(
    private val store: ObjectStore,
    private val media: MediaSource,
    private val state: StateStore,
    private val clock: Clock,
    private val events: EventSink,
    private val progress: UploadProgress = UploadProgress.None,
) {
    private enum class Phase { Stat, Archive, Put, Create, Part, Complete, Verify }

    private var buffer = ByteArray(0)

    /** `stopReason` is polled between parts so that a long multipart upload can pause and resume later. */
    fun upload(target: Target, record: FileRecord, stopReason: () -> String?): UploadOutcome {
        val key = Keys.objectKey(target, record.relPath)
        Keys.invalidReason(key)?.let { return UploadOutcome.KeyInvalid(it) }
        var phase = Phase.Stat
        return try {
            if (!stillUnchanged(target, record)) return UploadOutcome.LocalChanged
            record.remote?.let {
                phase = Phase.Archive
                archive(target, record, it)
            }
            var expected = ""
            if (record.size <= MIN_PART_SIZE) {
                discardSession(target, record)
                phase = Phase.Put
                progress.confirmed(record.relPath, 0, record.size)
                expected = putWhole(target, record, key)
            } else {
                val stopped = uploadParts(target, record, key, stopReason, { phase = it }, { expected = it })
                if (stopped != null) return stopped
            }
            phase = Phase.Verify
            // A confirmed upload is shown as complete, whatever the last progress report said.
            verify(key, record, expected).also {
                if (it is UploadOutcome.Uploaded) progress.confirmed(record.relPath, record.size, record.size)
            }
        } catch (e: Exception) {
            classify(phase, e, target, record)
        }
    }

    private fun classify(phase: Phase, e: Exception, target: Target, record: FileRecord): UploadOutcome {
        val reason = "${phase.name.lowercase()}: ${e.message ?: e.javaClass.simpleName}"
        return when (e) {
            is LocationAccessDenied -> {
                UploadOutcome.Blocked(BlockCause.LocationAccess, reason)
            }

            is StoreException.Auth -> {
                UploadOutcome.Blocked(BlockCause.Auth, reason)
            }

            is StoreException.Transport -> {
                if (phase == Phase.Put || phase == Phase.Complete) {
                    UploadOutcome.Ambiguous(reason)
                } else {
                    UploadOutcome.Transient(reason)
                }
            }

            is StoreException.Server, is StoreException.Rejected -> {
                UploadOutcome.Transient(reason)
            }

            is StoreException.BadDigest -> {
                UploadOutcome.BadDigest(reason)
            }

            is StoreException.PreconditionFailed -> {
                UploadOutcome.RemoteChanged
            }

            is StoreException.NoSuchUpload -> {
                state.deleteSession(target.id, record.relPath)
                UploadOutcome.Transient(reason)
            }

            is IOException -> {
                UploadOutcome.Unreadable(reason)
            }

            else -> {
                UploadOutcome.Transient(reason)
            }
        }
    }

    private fun stillUnchanged(target: Target, record: FileRecord): Boolean =
        media.stat(target, record.mediaId)?.let(record::sameContentAs) ?: false

    private fun archive(target: Target, record: FileRecord, old: RemoteObject) {
        val archiveKey = Keys.archiveKey(target, record.relPath, old.etag)
        store.copy(old.key, archiveKey, ifMatch = old.etag)
        events.emit(Level.Info, "archive", "${old.key} -> $archiveKey")
    }

    /** Returns the ETag the object must have. */
    private fun putWhole(target: Target, record: FileRecord, key: String): String =
        media.open(target, record.mediaId).use { source ->
            val body = readBody(source, 0, record.size.toInt())
            val expected = hex(body.md5)
            requireEtag("put", store.put(key, body), expected)
        }

    /** Returns a [UploadOutcome] when the upload ends early, null when it completed. */
    private fun uploadParts(
        target: Target,
        record: FileRecord,
        key: String,
        stopReason: () -> String?,
        enter: (Phase) -> Unit,
        completed: (etag: String) -> Unit,
    ): UploadOutcome? {
        enter(Phase.Create)
        val session = resumableSession(target, record, key) ?: newSession(target, record, key)
        val done = session.parts.associateBy { it.number }.toMutableMap()
        val partCount = ((record.size + session.partSize - 1) / session.partSize).toInt()

        fun confirmed() =
            done.keys.sumOf {
                minOf(
                    session.partSize.toLong(),
                    record.size - (it - 1L) * session.partSize,
                )
            }
        progress.confirmed(record.relPath, confirmed(), record.size)
        media.open(target, record.mediaId).use { source ->
            for (number in 1..partCount) {
                if (number in done) continue
                stopReason()?.let { return UploadOutcome.Blocked(BlockCause.Stopped, it) }
                enter(Phase.Part)
                val offset = (number - 1).toLong() * session.partSize
                val length = minOf(session.partSize.toLong(), record.size - offset).toInt()
                val body = readBody(source, offset, length)
                val etag =
                    requireEtag("part $number", store.uploadPart(key, session.uploadId, number, body), hex(body.md5))
                val part = CompletedPart(number, etag)
                state.addPart(target.id, record.relPath, part)
                done[number] = part
                progress.confirmed(record.relPath, confirmed(), record.size)
            }
        }
        enter(Phase.Stat)
        if (!stillUnchanged(target, record)) {
            abortQuietly(key, session.uploadId)
            state.deleteSession(target.id, record.relPath)
            return UploadOutcome.LocalChanged
        }
        enter(Phase.Complete)
        val parts = done.values.sortedBy { it.number }
        val returned = store.complete(key, session.uploadId, parts)
        state.deleteSession(target.id, record.relPath)
        completed(requireEtag("complete", returned, multipartEtag(parts)))
        return null
    }

    private fun resumableSession(target: Target, record: FileRecord, key: String): UploadSession? {
        val existing = state.session(target.id, record.relPath) ?: return null
        if (existing.key == key && existing.size == record.size && existing.mtimeSec == record.mtimeSec) {
            return existing
        }
        discardSession(target, record)
        return null
    }

    /** A session for an older version of the file is useless; abort it now instead of waiting for cleanup. */
    private fun discardSession(target: Target, record: FileRecord) {
        val existing = state.session(target.id, record.relPath) ?: return
        abortQuietly(existing.key, existing.uploadId)
        state.deleteSession(target.id, record.relPath)
    }

    private fun newSession(target: Target, record: FileRecord, key: String): UploadSession {
        val session =
            UploadSession(
                targetId = target.id,
                relPath = record.relPath,
                key = key,
                uploadId = store.createMultipart(key),
                size = record.size,
                mtimeSec = record.mtimeSec,
                partSize = partSizeFor(record.size),
                createdAtMs = clock.nowMs(),
            )
        state.putSession(session)
        return session
    }

    private fun verify(key: String, record: FileRecord, expectedEtag: String): UploadOutcome {
        val remote = store.head(key) ?: return UploadOutcome.Ambiguous("object missing after upload")
        if (remote.size != record.size) {
            return UploadOutcome.Ambiguous("uploaded size ${remote.size} != local size ${record.size}")
        }
        if (!remote.etag.equals(expectedEtag, ignoreCase = true)) {
            // Not Ambiguous: a later size/mtime check could adopt the wrong bytes. Upload again.
            return UploadOutcome.BadDigest("verify: bucket holds ETag ${remote.etag}, expected $expectedEtag")
        }
        return UploadOutcome.Uploaded(remote)
    }

    private fun requireEtag(step: String, returned: String, expected: String): String {
        if (!returned.equals(expected, ignoreCase = true)) {
            throw StoreException.BadDigest("$step: bucket answered ETag $returned, expected $expected")
        }
        return expected
    }

    private fun abortQuietly(key: String, uploadId: String) {
        runCatching { store.abort(key, uploadId) }
    }

    private fun readBody(source: RandomAccessSource, offset: Long, length: Int): Body {
        if (buffer.size < length) buffer = ByteArray(length)
        var filled = 0
        while (filled < length) {
            val n = source.read(offset + filled, buffer, filled, length - filled)
            if (n < 0) throw IOException("file ended at ${offset + filled}, expected ${offset + length}")
            filled += n
        }
        return Body(buffer, length, digest("MD5", length), digest("SHA-256", length))
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    /** S3's multipart ETag: md5 over the parts' binary md5s, then "-" and the part count. */
    private fun multipartEtag(parts: List<CompletedPart>): String {
        val md5 = MessageDigest.getInstance("MD5")
        parts.forEach { part ->
            md5.update(
                part.etag
                    .chunked(2)
                    .map { it.toInt(16).toByte() }
                    .toByteArray(),
            )
        }
        return hex(md5.digest()) + "-" + parts.size
    }

    private fun digest(algorithm: String, length: Int): ByteArray =
        MessageDigest.getInstance(algorithm).apply { update(buffer, 0, length) }.digest()
}
