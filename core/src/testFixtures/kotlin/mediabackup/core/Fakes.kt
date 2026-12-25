/*
 * In-memory implementations of every port, shared by the core tests, the
 * workbench and (later) the Android unit tests.
 *
 * [FakeObjectStore] is a tiny S3: objects, multipart uploads, ETags computed
 * like Hetzner's (MD5; `md5(part md5s)-N`), plus a script of faults keyed by
 * operation so tests can fail "the 3rd uploadPart" or "complete, after commit".
 */
package mediabackup.core

import java.security.MessageDigest

class FakeClock(var now: Long = 1_700_000_000_000L) : Clock {
    override fun nowMs() = now

    fun advanceSec(seconds: Long) {
        now += seconds * 1000
    }
}

class RecordingEvents : EventSink {
    val lines = mutableListOf<String>()

    override fun emit(level: Level, kind: String, message: String) {
        lines += "$level $kind $message"
    }
}

class InMemoryStateStore : StateStore {
    val metas = HashMap<Long, TargetMeta>()
    val records = LinkedHashMap<Pair<Long, String>, FileRecord>()
    val uploadSessions = HashMap<Pair<Long, String>, UploadSession>()

    override fun meta(targetId: Long) = metas[targetId] ?: TargetMeta(targetId)

    override fun putMeta(meta: TargetMeta) {
        metas[meta.targetId] = meta
    }

    override fun file(targetId: Long, relPath: String) = records[targetId to relPath]

    override fun files(targetId: Long) = records.values.filter { it.targetId == targetId }

    override fun fileCount(targetId: Long) = records.values.count { it.targetId == targetId }

    override fun put(record: FileRecord) {
        records[record.targetId to record.relPath] = record
    }

    override fun delete(targetId: Long, relPath: String) {
        records.remove(targetId to relPath)
    }

    override fun nextPending(targetId: Long, nowMs: Long) =
        files(targetId)
            .filter { it.state == FileState.Pending && it.nextAttemptAtMs <= nowMs }
            .maxWithOrNull(compareBy<FileRecord>({ it.mtimeSec }, { it.relPath }))

    override fun session(targetId: Long, relPath: String) = uploadSessions[targetId to relPath]

    override fun sessions(targetId: Long) = uploadSessions.values.filter { it.targetId == targetId }

    override fun putSession(session: UploadSession) {
        uploadSessions[session.targetId to session.relPath] = session
    }

    override fun addPart(targetId: Long, relPath: String, part: CompletedPart) {
        val s = uploadSessions.getValue(targetId to relPath)
        uploadSessions[targetId to relPath] = s.copy(parts = s.parts.filter { it.number != part.number } + part)
    }

    override fun deleteSession(targetId: Long, relPath: String) {
        uploadSessions.remove(targetId to relPath)
    }

    override fun <T> transaction(block: () -> T): T = block()
}

class FakeMediaSource : MediaSource {
    class Entry(var file: LocalFile, var bytes: ByteArray, var generation: Long)

    val entries = LinkedHashMap<Long, Entry>()
    var locationAccess = true
    private var nextId = 1L

    /** Like MediaStore's: bumped on every add or edit; [version] changes when the index is rebuilt. */
    var generation = 0L
    var version = "v1"
    val calls = mutableListOf<String>()

    fun add(relPath: String, bytes: ByteArray, mtimeSec: Long): LocalFile {
        val file = LocalFile(nextId++, relPath, bytes.size.toLong(), mtimeSec)
        entries[file.mediaId] = Entry(file, bytes, ++generation)
        return file
    }

    fun edit(mediaId: Long, bytes: ByteArray, mtimeSec: Long) {
        val e = entries.getValue(mediaId)
        e.bytes = bytes
        e.file = e.file.copy(size = bytes.size.toLong(), mtimeSec = mtimeSec)
        e.generation = ++generation
    }

    override fun cursor() = ScanCursor(version, generation)

    override fun changedSince(target: Target, since: ScanCursor): List<LocalFile>? {
        calls += "changedSince"
        if (since.version != version) return null
        return entries.values.filter { it.generation > since.generation }.map { it.file }
    }

    override fun count(target: Target) = entries.size

    fun remove(mediaId: Long) {
        entries.remove(mediaId)
    }

    fun bytesOf(relPath: String) = entries.values.first { it.file.relPath == relPath }.bytes

    override fun scan(target: Target): Sequence<LocalFile> {
        calls += "scan"
        return entries.values.map { it.file }.asSequence()
    }

    override fun stat(target: Target, mediaId: Long) = entries[mediaId]?.file

    override fun open(target: Target, mediaId: Long): RandomAccessSource {
        if (!locationAccess) throw LocationAccessDenied("ACCESS_MEDIA_LOCATION not granted")
        val bytes = entries[mediaId]?.bytes ?: throw java.io.FileNotFoundException("media $mediaId")
        return object : RandomAccessSource {
            override fun read(position: Long, buffer: ByteArray, offset: Int, length: Int): Int {
                if (position >= bytes.size) return -1
                val n = minOf(length.toLong(), bytes.size - position).toInt()
                System.arraycopy(bytes, position.toInt(), buffer, offset, n)
                return n
            }

            override fun close() = Unit
        }
    }
}

/** Simulates the process dying: an [Error], so no `catch (e: Exception)` in the core can swallow it. */
class Crash : Error("simulated process death")

/** When a scripted fault fires relative to the operation's effect. */
enum class FaultTiming { Before, AfterCommit }

class FakeObjectStore(private val clock: Clock) : ObjectStore {
    class Stored(val bytes: ByteArray, val lastModifiedSec: Long, val etag: String)

    private class Upload(val key: String, val initiatedMs: Long, val parts: HashMap<Int, ByteArray> = HashMap())

    val objects = java.util.TreeMap<String, Stored>()
    private val uploads = LinkedHashMap<String, Upload>()
    private var uploadCounter = 0
    val calls = mutableListOf<String>()

    /** (key, etag) of every object that was replaced by a different one. */
    val overwritten = mutableListOf<Pair<String, String>>()
    private val faults = mutableListOf<Triple<String, FaultTiming, () -> Exception>>()

    /** A bucket that answers success but misbehaves (the failure seen with other sync tools). */
    enum class Lie { StoreNothing, StoreOtherBytes, ReturnWrongEtag }

    private val lies = mutableListOf<Lie>()

    /** The next `put` answers 200 with the right ETag, yet does [lie]. */
    fun lieOnNextPut(lie: Lie) {
        lies += lie
    }

    /** The next call of `operation` fails with `error`, before or after its effect is applied. */
    fun failNext(operation: String, timing: FaultTiming = FaultTiming.Before, error: () -> Exception) {
        faults += Triple(operation, timing, error)
    }

    fun clearFaults() = faults.clear()

    val pendingUploadCount get() = uploads.size

    val pendingUploads get() = uploads.map { "${it.key}:${it.value.key}" }

    private fun <T> call(operation: String, effect: () -> T): T {
        calls += operation
        val fault = faults.firstOrNull { it.first == operation }
        if (fault != null) faults.remove(fault)
        if (fault?.second == FaultTiming.Before) throw fault.third()
        val result = effect()
        if (fault?.second == FaultTiming.AfterCommit) throw fault.third()
        return result
    }

    private fun nowSec() = clock.nowMs() / 1000

    private fun md5Hex(bytes: ByteArray) = MessageDigest.getInstance("MD5").digest(bytes).toHex()

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }

    private fun bodyBytes(body: Body): ByteArray {
        val bytes = body.bytes.copyOf(body.length)
        if (!MessageDigest.getInstance("MD5").digest(bytes).contentEquals(body.md5)) {
            throw StoreException.BadDigest("Content-MD5 mismatch")
        }
        return bytes
    }

    private fun store(key: String, stored: Stored) {
        objects[key]?.let { if (it.etag != stored.etag) overwritten += key to it.etag }
        objects[key] = stored
    }

    override fun head(key: String) =
        call("head") { objects[key]?.let { RemoteObject(key, it.bytes.size.toLong(), it.lastModifiedSec, it.etag) } }

    override fun list(prefix: String) =
        call("list") {
            objects
                .tailMap(prefix)
                .entries
                .takeWhile { it.key.startsWith(prefix) }
                .map {
                    RemoteObject(
                        it.key,
                        it.value.bytes.size
                            .toLong(),
                        it.value.lastModifiedSec,
                        it.value.etag,
                    )
                }
        }.asSequence()

    override fun listFolders(prefix: String) =
        call("listFolders") {
            objects.keys
                .filter { it.startsWith(prefix) }
                .mapNotNull { key ->
                    key.substring(prefix.length).indexOf('/').takeIf { it >= 0 }?.let {
                        prefix +
                            key.substring(prefix.length, prefix.length + it + 1)
                    }
                }.distinct()
        }

    override fun put(key: String, body: Body) =
        call("put") {
            val bytes = bodyBytes(body)
            val etag = md5Hex(bytes)
            when (lies.removeFirstOrNull()) {
                Lie.StoreNothing -> {
                    Unit
                }

                Lie.StoreOtherBytes -> {
                    val other = bytes.copyOf().also { it[0] = (it[0] + 1).toByte() }
                    store(key, Stored(other, nowSec(), md5Hex(other)))
                }

                Lie.ReturnWrongEtag -> {
                    store(key, Stored(bytes, nowSec(), etag))
                    return@call "0".repeat(32)
                }

                null -> {
                    store(key, Stored(bytes, nowSec(), etag))
                }
            }
            etag
        }

    override fun createMultipart(key: String) =
        call("createMultipart") {
            val id = "upload-${++uploadCounter}"
            uploads[id] = Upload(key, clock.nowMs())
            id
        }

    override fun uploadPart(key: String, uploadId: String, number: Int, body: Body) =
        call("uploadPart") {
            val upload = uploads[uploadId] ?: throw StoreException.NoSuchUpload(uploadId)
            val bytes = bodyBytes(body)
            upload.parts[number] = bytes
            md5Hex(bytes)
        }

    override fun complete(key: String, uploadId: String, parts: List<CompletedPart>) =
        call("complete") {
            val upload = uploads.remove(uploadId) ?: throw StoreException.NoSuchUpload(uploadId)
            val chunks = parts.map { upload.parts.getValue(it.number) }
            val joined = chunks.fold(ByteArray(0)) { acc, b -> acc + b }
            val digests = chunks.fold(ByteArray(0)) { acc, b -> acc + MessageDigest.getInstance("MD5").digest(b) }
            val etag = md5Hex(digests) + "-" + parts.size
            store(key, Stored(joined, nowSec(), etag))
            etag
        }

    override fun abort(key: String, uploadId: String) =
        call("abort") {
            uploads.remove(uploadId) ?: throw StoreException.NoSuchUpload(uploadId)
            Unit
        }

    override fun listMultipartUploads(prefix: String) =
        call("listMultipartUploads") {
            uploads.entries
                .filter { it.value.key.startsWith(prefix) }
                .map { PendingUpload(it.value.key, it.key, it.value.initiatedMs) }
        }.asSequence()

    override fun copy(from: String, to: String, ifMatch: String) =
        call("copy") {
            val src = objects[from]
            if (src == null || src.etag != ifMatch.trim('"')) throw StoreException.PreconditionFailed(from)
            objects[to] = Stored(src.bytes, nowSec(), src.etag)
        }

    override fun serverTimeMs() = call("serverTime") { clock.nowMs() }
}
