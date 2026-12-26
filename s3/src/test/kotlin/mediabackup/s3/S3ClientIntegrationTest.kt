package mediabackup.s3

import mediabackup.core.Body
import mediabackup.core.CompletedPart
import mediabackup.core.ConnectionProblem
import mediabackup.core.ConnectionResult
import mediabackup.core.DrainResult
import mediabackup.core.Drainer
import mediabackup.core.FakeClock
import mediabackup.core.FakeMediaSource
import mediabackup.core.InMemoryStateStore
import mediabackup.core.MIN_PART_SIZE
import mediabackup.core.Mode
import mediabackup.core.RecordingEvents
import mediabackup.core.StoreException
import mediabackup.core.Target
import mediabackup.core.checkConnection
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import kotlin.math.abs
import kotlin.random.Random

/**
 * The S3 client against a real S3 server in Docker. RustFS is the stand-in for
 * Hetzner: it matched Hetzner on every row of the probe (§3.3). Skipped when
 * Docker is not available.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3ClientIntegrationTest {
    private lateinit var server: GenericContainer<*>
    private lateinit var client: S3Client
    private lateinit var config: S3Config

    @BeforeAll
    fun start() {
        assumeTrue(runCatching { DockerClientFactory.instance().isDockerAvailable }.getOrDefault(false), "no Docker")
        server =
            GenericContainer(RUSTFS_IMAGE)
                .withExposedPorts(9000)
                .withEnv("RUSTFS_ACCESS_KEY", "testkey")
                .withEnv("RUSTFS_SECRET_KEY", "testsecret123")
                .waitingFor(Wait.forListeningPort())
        server.start()
        config =
            S3Config(
                "http://${server.host}:${server.getMappedPort(9000)}",
                "us-east-1",
                "bucket-${UUID.randomUUID().toString().take(8)}",
                Credentials("testkey", "testsecret123"),
            )
        createBucket(config)
        client = S3Client(config)
    }

    @AfterAll
    fun stop() {
        if (::server.isInitialized) server.stop()
    }

    private fun body(bytes: ByteArray, md5Of: ByteArray = bytes) =
        Body(
            bytes,
            bytes.size,
            MessageDigest.getInstance("MD5").digest(md5Of),
            MessageDigest.getInstance("SHA-256").digest(bytes),
        )

    @Test
    fun `put, head and list round-trip awkward keys`() {
        val keys = listOf("odd/a b.jpg", "odd/plus+sign.jpg", "odd/pct%25.jpg", "odd/ümlaut é.jpg", "odd/t~lde.jpg")
        for (key in keys) client.put(key, body(key.toByteArray()))
        assertEquals(
            keys.sorted(),
            client
                .list("odd/")
                .map { it.key }
                .toList()
                .sorted(),
        )
        val head = client.head("odd/ümlaut é.jpg")!!
        assertEquals("odd/ümlaut é.jpg".toByteArray().size.toLong(), head.size)
        assertNull(client.head("odd/missing.jpg"))
    }

    @Test
    fun `listing paginates past 1000 keys`() {
        repeat(1005) { client.put("many/%04d".format(it), body(byteArrayOf(it.toByte()))) }
        assertEquals(1005, client.list("many/").count())
    }

    @Test
    fun `wrong Content-MD5 is rejected and creates nothing`() {
        assertThrows<StoreException.BadDigest> {
            client.put(
                "md5/bad",
                body("abc".toByteArray(), md5Of = "x".toByteArray()),
            )
        }
        assertNull(client.head("md5/bad"))
    }

    @Test
    fun `multipart upload, abort and vanished uploads`() {
        val p1 = Random(1).nextBytes(5 * 1024 * 1024)
        val p2 = Random(2).nextBytes(1024)
        val id = client.createMultipart("mp/video.mp4")
        assertTrue(client.listMultipartUploads("mp/").any { it.uploadId == id })
        assertThrows<StoreException.BadDigest> { client.uploadPart("mp/video.mp4", id, 2, body(p2, md5Of = p1)) }
        val e1 = client.uploadPart("mp/video.mp4", id, 1, body(p1))
        val e2 = client.uploadPart("mp/video.mp4", id, 2, body(p2))
        val etag = client.complete("mp/video.mp4", id, listOf(CompletedPart(1, e1), CompletedPart(2, e2)))
        assertTrue(etag.endsWith("-2"), etag)
        assertEquals((p1.size + p2.size).toLong(), client.head("mp/video.mp4")!!.size)

        val gone = client.createMultipart("mp/gone.mp4")
        client.abort("mp/gone.mp4", gone)
        assertThrows<StoreException.NoSuchUpload> { client.uploadPart("mp/gone.mp4", gone, 1, body(p2)) }
    }

    @Test
    fun `copy honours If-Match`() {
        val etag = client.put("cp/src.jpg", body("src".toByteArray()))
        client.copy("cp/src.jpg", "cp/archive/src.jpg.$etag", ifMatch = etag)
        assertEquals(3L, client.head("cp/archive/src.jpg.$etag")!!.size)
        assertThrows<StoreException.PreconditionFailed> { client.copy("cp/src.jpg", "cp/no.jpg", ifMatch = "0000") }
        assertThrows<StoreException.PreconditionFailed> { client.copy("cp/missing.jpg", "cp/no.jpg", ifMatch = etag) }
    }

    @Test
    fun `server time and wrong credentials`() {
        assertTrue(abs(client.serverTimeMs() - System.currentTimeMillis()) < 60_000)
        val wrong = S3Client(config.copy(credentials = Credentials("testkey", "wrong")))
        assertThrows<StoreException.Auth> { wrong.head("anything") ?: wrong.list("").count() }
    }

    @Test
    fun `setup checks - folders, a missing bucket and the connection check`() {
        listOf(
            "fold/a/x.jpg",
            "fold/a/y.jpg",
            "fold/b/z.jpg",
            "fold/top.jpg",
        ).forEach { client.put(it, body(ByteArray(3))) }
        assertEquals(listOf("fold/a/", "fold/b/"), client.listFolders("fold/"))
        assertTrue("fold/" in client.listFolders(""))

        val missing = S3Client(config.copy(bucket = "no-such-bucket-${UUID.randomUUID().toString().take(8)}"))
        assertThrows<StoreException.NoSuchBucket> { missing.listFolders("") }

        val clock = FakeClock(System.currentTimeMillis())
        assertTrue(checkConnection(client, clock) is ConnectionResult.Connected)
        assertEquals(
            ConnectionProblem.BucketNotFound,
            (checkConnection(missing, clock) as ConnectionResult.Problem).kind,
        )
        val wrong = S3Client(config.copy(credentials = Credentials("testkey", "wrong")))
        assertEquals(ConnectionProblem.Credentials, (checkConnection(wrong, clock) as ConnectionResult.Problem).kind)
    }

    @Test
    fun `body bytes are reported while a request is sent`() {
        val seen = mutableListOf<Long>()
        val counting = S3Client(config, onBodyBytes = { seen += it })
        counting.put("progress/one.bin", body(ByteArray(1 shl 20) { it.toByte() }))
        assertEquals(1L shl 20, seen.last())
        assertTrue(seen.size >= 4)
        assertEquals(seen.sorted(), seen)
    }

    @Test
    fun `end to end - the drainer mirrors a folder through the real client`() {
        val clock = FakeClock(System.currentTimeMillis())
        val media = FakeMediaSource()
        media.add("small.jpg", Random(3).nextBytes(1234), clock.now / 1000 - 60)
        media.add("big.mp4", Random(4).nextBytes(MIN_PART_SIZE * 2 + 77), clock.now / 1000 - 60)
        val drainer = Drainer(media, client, InMemoryStateStore(), clock, RecordingEvents())
        val target = Target(1, "DCIM/Camera/", "e2e/camera/")

        assertEquals(DrainResult.Drained, drainer.drain(target, Mode.Background, { null }, { null }))

        val objects = client.list("e2e/camera/").associateBy { it.key }
        assertEquals(setOf("e2e/camera/small.jpg", "e2e/camera/big.mp4"), objects.keys)
        assertTrue(objects.getValue("e2e/camera/big.mp4").etag.endsWith("-3"))
        assertEquals(md5Hex(media.bytesOf("small.jpg")), objects.getValue("e2e/camera/small.jpg").etag)
        assertArrayEquals(
            MessageDigest.getInstance("MD5").digest(media.bytesOf("small.jpg")),
            hex(objects.getValue("e2e/camera/small.jpg").etag),
        )
    }

    private fun md5Hex(bytes: ByteArray) =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") {
            "%02x".format(it)
        }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    companion object {
        /** RustFS v1.1.0, pinned by digest. */
        const val RUSTFS_IMAGE =
            "rustfs/rustfs@sha256:2b7ab5b97481d4670de29826b09999ec809ad94e1825cec39642023477742620"

        /** Bucket creation is not part of [mediabackup.core.ObjectStore]: a signed PUT on the bucket path. */
        fun createBucket(config: S3Config) {
            val url = config.endpoint.toHttpUrl()
            val path = SigV4.encodePath(config.bucket, null)
            val signed =
                SigV4(config.credentials, config.region)
                    .sign("PUT", "${url.host}:${url.port}", path, emptyList(), emptyMap(), EMPTY_SHA256, Instant.now())
            val request =
                Request
                    .Builder()
                    .url(url.newBuilder().encodedPath(path).build())
                    .put(ByteArray(0).toRequestBody(null))
                    .apply { signed.forEach { (name, value) -> header(name, value) } }
                    .build()
            OkHttpClient().newCall(request).execute().use { check(it.isSuccessful) { "create bucket: ${it.code}" } }
        }

        private const val EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }
}
