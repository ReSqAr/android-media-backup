/*
 * The Hetzner probe (design §10.1) with our own S3 client: the same questions as
 * `docs/probe/hetzner_probe.py`, answered by the code the app will ship.
 *
 * Safety: every key goes through [Probe.key], inside one fresh
 * `backup_test_<UTC ts>_<random>/` prefix; cleanup deletes only keys this run
 * wrote and aborts only uploads it created.
 */
package mediabackup.probe

import mediabackup.core.Body
import mediabackup.core.CompletedPart
import mediabackup.core.StoreException
import mediabackup.s3.S3Client
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.random.Random

class Probe(private val client: S3Client) {
    private val prefix =
        "backup_test_" +
            DateTimeFormatter
                .ofPattern("yyyyMMdd'T'HHmmss'Z'")
                .withZone(ZoneOffset.UTC)
                .format(Instant.now()) + "_" + UUID.randomUUID().toString().take(6) + "/"
    private val written = LinkedHashSet<String>()
    private val uploads = mutableListOf<Pair<String, String>>()
    private val rows = mutableListOf<Triple<String, String, String>>()

    private fun key(name: String) = (prefix + name).also { written += it }

    private fun row(check: String, ok: Boolean?, detail: String = "") {
        val result =
            when (ok) {
                true -> "OK"
                false -> "FAIL"
                null -> "INFO"
            }
        rows += Triple(check, result, detail)
        System.err.println("  %-5s %s  %s".format(result, check, detail))
    }

    private fun body(bytes: ByteArray, md5Of: ByteArray = bytes) =
        Body(bytes, bytes.size, md5(md5Of), MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun md5(b: ByteArray) = MessageDigest.getInstance("MD5").digest(b)

    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    private fun check(name: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            row(name, false, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private inline fun <reified E : Exception> expect(name: String, block: () -> Unit) {
        try {
            block()
            row(name, false, "accepted")
        } catch (e: Exception) {
            row(name, e is E, "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun run(): Int {
        System.err.println("scratch prefix: $prefix")
        try {
            checks()
        } finally {
            uploads.forEach { (k, id) -> runCatching { client.abort(k, id) } }
            written.forEach { runCatching { client.delete(it) } }
            val left = client.list(prefix).count()
            row("cleanup: scratch prefix empty", left == 0, "$left key(s) left")
        }
        println("| Check | Result | Detail |\n| --- | --- | --- |")
        rows.forEach { (c, r, d) -> println("| $c | $r | ${d.replace("|", "/")} |") }
        return if (rows.any { it.second == "FAIL" }) 1 else 0
    }

    private fun checks() {
        val small = Random.nextBytes(64 * 1024)
        val smallKey = key("small.bin")
        check("put + head") {
            val etag = client.put(smallKey, body(small))
            row("single-part ETag == MD5", etag == hex(md5(small)), etag)
            val head = client.head(smallKey)
            row("head size", head?.size == small.size.toLong(), head.toString())
        }
        expect<StoreException.BadDigest>("wrong Content-MD5 rejected") {
            client.put(key("bad.bin"), body(small, md5Of = byteArrayOf(1)))
        }
        check("server time") {
            row(
                "clock skew (server - local)",
                null,
                "${(client.serverTimeMs() - System.currentTimeMillis()) / 1000.0} s",
            )
        }
        check("list odd keys") {
            val names = listOf("a b.jpg", "plus+.jpg", "pct%25.jpg", "ümlaut é.jpg", "sub/x.mp4")
            names.forEach { client.put(key("odd/$it"), body(it.toByteArray())) }
            val listed = client.list(prefix + "odd/").map { it.key.removePrefix(prefix + "odd/") }.toSet()
            row("list returns odd keys exactly", listed == names.toSet(), listed.toString())
        }
        check("multipart") {
            val mpKey = key("multipart.bin")
            val p1 = Random.nextBytes(5 * 1024 * 1024)
            val p2 = Random.nextBytes(1024 * 1024)
            val id = client.createMultipart(mpKey).also { uploads += mpKey to it }
            row("listMultipartUploads sees it", client.listMultipartUploads(prefix).any { it.uploadId == id })
            expect<StoreException.BadDigest>("part with wrong Content-MD5 rejected") {
                client.uploadPart(mpKey, id, 2, body(p2, md5Of = p1))
            }
            val parts =
                listOf(
                    CompletedPart(1, client.uploadPart(mpKey, id, 1, body(p1))),
                    CompletedPart(2, client.uploadPart(mpKey, id, 2, body(p2))),
                )
            val etag = client.complete(mpKey, id, parts)
            row("multipart ETag == md5(part md5s)-N", etag == hex(md5(md5(p1) + md5(p2))) + "-2", etag)
        }
        check("abort") {
            val k = key("aborted.bin")
            val id = client.createMultipart(k)
            client.abort(k, id)
            expect<StoreException.NoSuchUpload>("part after abort -> NoSuchUpload") {
                client.uploadPart(k, id, 1, body(small))
            }
        }
        check("copy") {
            val etag = client.head(smallKey)!!.etag
            client.copy(smallKey, key("archive/small.bin.$etag"), ifMatch = etag)
            row("copy with If-Match", true)
            expect<StoreException.PreconditionFailed>("copy with wrong If-Match rejected") {
                client.copy(smallKey, key("archive/never.bin"), ifMatch = "0000")
            }
        }
    }
}
