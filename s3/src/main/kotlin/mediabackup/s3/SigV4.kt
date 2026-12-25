/*
 * AWS Signature Version 4 for S3 path-style requests.
 *
 * ```text
 *   canonical = METHOD \n encodedPath \n canonicalQuery \n
 *               lower(name):trim(value)\n …  \n signedHeaderNames \n payloadSha256Hex
 *   toSign    = "AWS4-HMAC-SHA256" \n amzDate \n scope \n sha256Hex(canonical)
 *   key       = HMAC(HMAC(HMAC(HMAC("AWS4"+secret, yyyyMMdd), region), "s3"), "aws4_request")
 *   signature = hex(HMAC(key, toSign))
 * ```
 *
 * Encoding is the part that breaks in practice. S3 wants every byte outside
 * `A-Z a-z 0-9 - _ . ~` percent-encoded (upper-case hex) in query names and
 * values, and in the path except for `/`. [uriEncode] is used both to build the
 * URL that is sent and to build the canonical request, so the two cannot drift.
 */
package mediabackup.s3

import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class Credentials(val accessKeyId: String, val secretKey: String) {
    override fun toString() = "Credentials($accessKeyId, ***)"
}

class SigV4(private val credentials: Credentials, private val region: String) {
    /** Returns the headers to add: `x-amz-date`, `x-amz-content-sha256`, `Authorization`. */
    fun sign(
        method: String,
        host: String,
        encodedPath: String,
        query: List<Pair<String, String>>,
        headers: Map<String, String>,
        payloadSha256Hex: String,
        now: Instant,
    ): Map<String, String> {
        val amzDate = AMZ_DATE.format(now)
        val day = amzDate.substring(0, 8)
        val all =
            (headers + mapOf("host" to host, "x-amz-date" to amzDate, "x-amz-content-sha256" to payloadSha256Hex))
                .mapKeys { it.key.lowercase() }
                .toSortedMap()
        val signedHeaders = all.keys.joinToString(";")
        val canonical =
            listOf(
                method,
                encodedPath,
                canonicalQuery(query),
                all.entries.joinToString("") { "${it.key}:${it.value.trim()}\n" },
                signedHeaders,
                payloadSha256Hex,
            ).joinToString("\n")
        val scope = "$day/$region/s3/aws4_request"
        val toSign = listOf("AWS4-HMAC-SHA256", amzDate, scope, sha256Hex(canonical.toByteArray())).joinToString("\n")
        val key =
            listOf(region, "s3", "aws4_request").fold(hmac("AWS4${credentials.secretKey}".toByteArray(), day)) {
                k,
                part,
                ->
                hmac(k, part)
            }
        val signature = hmac(key, toSign).toHex()
        return mapOf(
            "x-amz-date" to amzDate,
            "x-amz-content-sha256" to payloadSha256Hex,
            "Authorization" to
                "AWS4-HMAC-SHA256 Credential=${credentials.accessKeyId}/$scope, " +
                "SignedHeaders=$signedHeaders, Signature=$signature",
        )
    }

    companion object {
        private val AMZ_DATE = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)

        fun canonicalQuery(query: List<Pair<String, String>>): String =
            query
                .map { uriEncode(it.first, encodeSlash = true) to uriEncode(it.second, encodeSlash = true) }
                .sortedWith(compareBy({ it.first }, { it.second }))
                .joinToString("&") { "${it.first}=${it.second}" }

        fun encodePath(bucket: String, key: String?): String =
            "/" + uriEncode(bucket, encodeSlash = true) + (key?.let { "/" + uriEncode(it, encodeSlash = false) } ?: "")

        fun uriEncode(value: String, encodeSlash: Boolean): String {
            val out = StringBuilder()
            for (byte in value.toByteArray(Charsets.UTF_8)) {
                val c = byte.toInt() and 0xff
                val unreserved =
                    c in 'A'.code..'Z'.code || c in 'a'.code..'z'.code || c in '0'.code..'9'.code ||
                        c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
                when {
                    unreserved -> out.append(c.toChar())
                    c == '/'.code && !encodeSlash -> out.append('/')
                    else -> out.append('%').append(HEX[c shr 4]).append(HEX[c and 0xf])
                }
            }
            return out.toString()
        }

        private const val HEX = "0123456789ABCDEF"

        fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

        private fun hmac(key: ByteArray, data: String): ByteArray =
            Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(data.toByteArray(Charsets.UTF_8))
            }

        internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
    }
}
