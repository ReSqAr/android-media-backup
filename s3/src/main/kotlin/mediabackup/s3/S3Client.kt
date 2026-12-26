/*
 * Our own S3 client (design §5.1, Q5): the eight operations the core needs,
 * path-style, SigV4 with a signed payload hash, `Content-MD5` on every body.
 *
 * ```text
 *   operation ──> request(op, method, key, query, headers, body) ──> 2xx ──> parse
 *                                     │
 *                                     ├─ IOException ─────────────────────> Transport
 *                                     └─ non-2xx, or 200 with <Error> body ─> failure(op, status, code)
 * ```
 *
 * [failure] is the single mapping from HTTP to [StoreException]. Two Hetzner
 * facts from the probe live there: a vanished multipart upload is reported as
 * `NoSuchKey`, and `CopyObject` with a stale `If-Match` is `PreconditionFailed`.
 * Retries are disabled in OkHttp: the core owns retry policy, and a silent
 * transport retry of a Complete would hide exactly the ambiguity the core
 * tracks.
 */
package mediabackup.s3

import mediabackup.core.Body
import mediabackup.core.CompletedPart
import mediabackup.core.ObjectStore
import mediabackup.core.PendingUpload
import mediabackup.core.RemoteObject
import mediabackup.core.StoreException
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Base64
import java.util.concurrent.TimeUnit

data class S3Config(
    val endpoint: String,
    val region: String,
    val bucket: String,
    val credentials: Credentials,
)

class S3Client(
    private val config: S3Config,
    private val http: OkHttpClient = defaultHttpClient(),
    private val now: () -> Instant = Instant::now,
    /** Bytes of the current request body written to the connection so far; for display only. */
    private val onBodyBytes: (Long) -> Unit = {},
) : ObjectStore {
    private enum class Op { Head, List, Put, Create, Part, Complete, Abort, ListUploads, Copy, Time, Delete }

    private class Response(val status: Int, val headers: Headers, val body: ByteArray)

    private val base: HttpUrl = config.endpoint.trimEnd('/').toHttpUrl()
    private val signer = SigV4(config.credentials, config.region)

    override fun head(key: String): RemoteObject? {
        val r = request(Op.Head, "HEAD", key, allowNotFound = true) ?: return null
        return RemoteObject(
            key = key,
            size = r.headers["Content-Length"]!!.toLong(),
            lastModifiedSec = ZonedDateTime.parse(r.headers["Last-Modified"]!!, HTTP_DATE).toEpochSecond(),
            etag = r.headers["ETag"]!!.trim('"'),
        )
    }

    override fun list(prefix: String): Sequence<RemoteObject> =
        sequence {
            var token: String? = null
            do {
                val query = mutableListOf("list-type" to "2", "prefix" to prefix)
                token?.let { query += "continuation-token" to it }
                val doc = parseXml(request(Op.List, "GET", null, query)!!.body.inputStream(), "Contents")
                for (c in doc.records) {
                    yield(
                        RemoteObject(
                            key = c.getValue("Key"),
                            size = c.getValue("Size").toLong(),
                            lastModifiedSec = Instant.parse(c.getValue("LastModified")).epochSecond,
                            etag = c.getValue("ETag").trim('"'),
                        ),
                    )
                }
                token = doc.field("NextContinuationToken")
            } while (doc.field("IsTruncated") == "true")
        }

    override fun listFolders(prefix: String): List<String> {
        val folders = mutableListOf<String>()
        var token: String? = null
        do {
            val query = mutableListOf("list-type" to "2", "prefix" to prefix, "delimiter" to "/")
            token?.let { query += "continuation-token" to it }
            val doc = parseXml(request(Op.List, "GET", null, query)!!.body.inputStream(), "CommonPrefixes")
            doc.records.mapNotNullTo(folders) { it["Prefix"] }
            token = doc.field("NextContinuationToken")
        } while (doc.field("IsTruncated") == "true")
        return folders
    }

    override fun put(key: String, body: Body): String =
        request(Op.Put, "PUT", key, body = body)!!.headers["ETag"]!!.trim('"')

    override fun createMultipart(key: String): String {
        val r = request(Op.Create, "POST", key, listOf("uploads" to ""))!!
        return parseXml(r.body.inputStream()).field("UploadId")!!
    }

    override fun uploadPart(key: String, uploadId: String, number: Int, body: Body): String =
        request(Op.Part, "PUT", key, listOf("partNumber" to "$number", "uploadId" to uploadId), body = body)!!
            .headers["ETag"]!!
            .trim('"')

    override fun complete(key: String, uploadId: String, parts: List<CompletedPart>): String {
        val xml =
            parts
                .joinToString("", "<CompleteMultipartUpload>", "</CompleteMultipartUpload>") {
                    "<Part><PartNumber>${it.number}</PartNumber><ETag>\"${xmlEscape(it.etag)}\"</ETag></Part>"
                }.toByteArray()
        val r = request(Op.Complete, "POST", key, listOf("uploadId" to uploadId), body = bodyOf(xml))!!
        return parseXml(r.body.inputStream()).field("ETag")!!.trim('"')
    }

    override fun abort(key: String, uploadId: String) {
        request(Op.Abort, "DELETE", key, listOf("uploadId" to uploadId))
    }

    override fun listMultipartUploads(prefix: String): Sequence<PendingUpload> =
        sequence {
            var keyMarker: String? = null
            var idMarker: String? = null
            do {
                val query = mutableListOf("uploads" to "", "prefix" to prefix)
                keyMarker?.let { query += "key-marker" to it }
                idMarker?.let { query += "upload-id-marker" to it }
                val doc = parseXml(request(Op.ListUploads, "GET", null, query)!!.body.inputStream(), "Upload")
                for (u in doc.records) {
                    yield(
                        PendingUpload(
                            u.getValue("Key"),
                            u.getValue("UploadId"),
                            Instant.parse(u.getValue("Initiated")).toEpochMilli(),
                        ),
                    )
                }
                keyMarker = doc.field("NextKeyMarker")
                idMarker = doc.field("NextUploadIdMarker")
            } while (doc.field("IsTruncated") == "true")
        }

    override fun copy(from: String, to: String, ifMatch: String) {
        val source = SigV4.encodePath(config.bucket, from)
        val headers = mapOf("x-amz-copy-source" to source, "x-amz-copy-source-if-match" to "\"${ifMatch.trim('"')}\"")
        request(Op.Copy, "PUT", to, headers = headers)
    }

    /**
     * Not part of [ObjectStore] on purpose: the app never deletes, and the core
     * cannot reach this. Only the probe uses it, to empty its scratch prefix.
     */
    fun delete(key: String) {
        request(Op.Delete, "DELETE", key)
    }

    override fun serverTimeMs(): Long {
        val r = request(Op.Time, "HEAD", null)!!
        return ZonedDateTime.parse(r.headers["Date"]!!, HTTP_DATE).toInstant().toEpochMilli()
    }

    private fun request(
        op: Op,
        method: String,
        key: String?,
        query: List<Pair<String, String>> = emptyList(),
        headers: Map<String, String> = emptyMap(),
        body: Body? = null,
        allowNotFound: Boolean = false,
    ): Response? {
        val path = SigV4.encodePath(config.bucket, key)
        val encodedQuery = SigV4.canonicalQuery(query).ifEmpty { null }
        val url =
            base
                .newBuilder()
                .encodedPath(path)
                .encodedQuery(encodedQuery)
                .build()
        val payloadHash = body?.sha256?.toHexString() ?: EMPTY_SHA256
        val contentHeaders = body?.let { mapOf("Content-MD5" to Base64.getEncoder().encodeToString(it.md5)) }.orEmpty()
        val signed = signer.sign(method, hostHeader(url), path, query, headers + contentHeaders, payloadHash, now())
        val requestBody: RequestBody? =
            when {
                body != null -> CountingBody(body.bytes, body.length, onBodyBytes)
                method == "POST" || method == "PUT" -> ByteArray(0).toRequestBody(null)
                else -> null
            }
        val request =
            Request
                .Builder()
                .url(url)
                .method(method, requestBody)
                .apply {
                    (headers + contentHeaders + signed).forEach { (name, value) -> header(name, value) }
                }.build()
        val response =
            try {
                http.newCall(request).execute().use { Response(it.code, it.headers, it.body.bytes()) }
            } catch (e: IOException) {
                throw StoreException.Transport("$method ${key ?: ""}: ${e.message}", e)
            }
        if (allowNotFound && response.status == 404) return null
        val error = errorOf(response)
        if (error != null) throw failure(op, response.status, error.first, "$method ${key ?: ""}: ${error.second}")
        return response
    }

    /** (code, message) for a failed response; S3 may also send an `<Error>` with status 200. */
    private fun errorOf(r: Response): Pair<String?, String>? {
        val parsed = runCatching { if (r.body.isNotEmpty()) parseXml(r.body.inputStream()) else null }.getOrNull()
        if (r.status in 200..299 && parsed?.root != "Error") return null
        val code = parsed?.field("Code")
        return code to "${r.status} ${code ?: ""} ${parsed?.field("Message") ?: ""}".trim()
    }

    private fun failure(op: Op, status: Int, code: String?, message: String): StoreException =
        when {
            code == "RequestTimeTooSkewed" -> StoreException.Rejected(message)
            code == "NoSuchBucket" -> StoreException.NoSuchBucket(message)
            status == 401 || status == 403 || code in AUTH_CODES -> StoreException.Auth(message)
            code == "BadDigest" || code == "InvalidDigest" -> StoreException.BadDigest(message)
            code == "NoSuchUpload" -> StoreException.NoSuchUpload(message)
            code == "NoSuchKey" && op in MULTIPART_OPS -> StoreException.NoSuchUpload(message)
            status == 412 || code == "PreconditionFailed" -> StoreException.PreconditionFailed(message)
            op == Op.Copy && status == 404 -> StoreException.PreconditionFailed(message)
            status >= 500 || status == 429 || code == "SlowDown" -> StoreException.Server(message)
            else -> StoreException.Rejected(message)
        }

    private fun hostHeader(url: HttpUrl): String =
        if (url.port == HttpUrl.defaultPort(url.scheme)) url.host else "${url.host}:${url.port}"

    private fun bodyOf(bytes: ByteArray) =
        Body(
            bytes,
            bytes.size,
            MessageDigest.getInstance("MD5").digest(bytes),
            MessageDigest.getInstance("SHA-256").digest(bytes),
        )

    private fun ByteArray.toHexString() = joinToString("") { "%02x".format(it) }

    companion object {
        private val HTTP_DATE: DateTimeFormatter = DateTimeFormatter.RFC_1123_DATE_TIME
        private val OCTET_STREAM = "application/octet-stream".toMediaType()
        private const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
        private val AUTH_CODES = setOf("InvalidAccessKeyId", "SignatureDoesNotMatch", "AccessDenied")
        private val MULTIPART_OPS = setOf(Op.Part, Op.Complete, Op.Abort)

        fun defaultHttpClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .retryOnConnectionFailure(false)
                // Reuse a connection only shortly after its last request: servers and routers drop idle
                // sockets silently, and a request on such a socket ends in "connection reset".
                .connectionPool(ConnectionPool(2, 20, TimeUnit.SECONDS))
                .build()
    }
}

/** Writes the body in 64 KiB pieces and reports progress every 256 KiB, so it moves smoothly within a part. */
private class CountingBody(
    private val bytes: ByteArray,
    private val length: Int,
    private val report: (Long) -> Unit,
) : RequestBody() {
    override fun contentType() = OCTET_STREAM_TYPE

    override fun contentLength() = length.toLong()

    override fun writeTo(sink: okio.BufferedSink) {
        var written = 0
        var reported = 0
        while (written < length) {
            val n = minOf(CHUNK, length - written)
            sink.write(bytes, written, n)
            written += n
            if (written - reported >= REPORT_STEP || written == length) {
                sink.flush()
                reported = written
                report(written.toLong())
            }
        }
    }

    private companion object {
        const val CHUNK = 64 * 1024
        const val REPORT_STEP = 256 * 1024
        val OCTET_STREAM_TYPE = "application/octet-stream".toMediaType()
    }
}
