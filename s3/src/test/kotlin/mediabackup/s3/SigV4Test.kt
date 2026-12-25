package mediabackup.s3

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Reference signatures were computed with botocore's `S3SigV4Auth` for the same
 * inputs (credentials from AWS's documentation examples), so these pin our
 * canonicalisation to the reference implementation, including the awkward
 * characters: space, `+`, `%`, `~`, `/` in query values, non-ASCII.
 */
class SigV4Test {
    private val signer = SigV4(Credentials("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"), "nbg1")
    private val host = "nbg1.your-objectstorage.com"
    private val now = Instant.parse("2026-12-25T08:00:00Z")
    private val empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    private val hello = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824"
    private val md5 = mapOf("Content-MD5" to "XUFAKrxLKna5cZ2REBfFkg==")

    private fun signature(
        method: String,
        key: String?,
        query: List<Pair<String, String>>,
        headers: Map<String, String>,
        payload: String,
    ): String {
        val path = SigV4.encodePath("bucket", key)
        return signer
            .sign(method, host, path, query, headers, payload, now)
            .getValue("Authorization")
            .substringAfter("Signature=")
    }

    @Test
    fun `list with an awkward prefix`() {
        assertEquals(
            "5c539a37ffdfa1ee280d47ad0955664a18a8f8b7de337baa0854da0d7b4ddbae",
            signature("GET", null, listOf("list-type" to "2", "prefix" to "phones/pixel 11/ü+%"), emptyMap(), empty),
        )
    }

    @Test
    fun `put with an awkward key and Content-MD5`() {
        assertEquals(
            "d2133ba7020ac17ad77586a11a32e89eaef935bd37cd44d722150ad567f5f3c6",
            signature("PUT", "phones/a b+c%d/ümlaut é.jpg", emptyList(), md5, hello),
        )
    }

    @Test
    fun `create multipart with a valueless query parameter`() {
        assertEquals(
            "6f3f4aaa16f8e1d603c12131bb0abb6d20eece7a18907193bf8b3ee5be5b7498",
            signature("POST", "k.mp4", listOf("uploads" to ""), emptyMap(), empty),
        )
    }

    @Test
    fun `upload part with an upload id needing escapes`() {
        assertEquals(
            "69ac5c9a207306c221a24430a256d276b7de31fe8de1aac8d4dace70eb2e7d26",
            signature("PUT", "k.mp4", listOf("partNumber" to "3", "uploadId" to "2~abc/def+=="), md5, hello),
        )
    }

    @Test
    fun `copy with signed copy-source headers`() {
        val headers = mapOf("x-amz-copy-source" to "/bucket/a%20b.jpg", "x-amz-copy-source-if-match" to "\"abc\"")
        assertEquals(
            "435128e306c25e590f2d1bc3a0c92c41d117cab97f6de9f4e24615cc65afcea6",
            signature("PUT", "arch/x.jpg.etag", emptyList(), headers, empty),
        )
    }

    @Test
    fun `path encoding keeps slashes in keys only`() {
        assertEquals("/b/a%20b/%C3%BC%2B~.jpg", SigV4.encodePath("b", "a b/ü+~.jpg"))
        assertEquals("a%2Fb", SigV4.uriEncode("a/b", encodeSlash = true))
    }
}
