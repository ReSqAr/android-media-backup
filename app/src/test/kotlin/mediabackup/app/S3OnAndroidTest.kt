package mediabackup.app

import mediabackup.s3.Credentials
import mediabackup.s3.S3Client
import mediabackup.s3.S3Config
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The app ships without kxml2: the S3 client must parse with Android's own XmlPullParser. */
@RunWith(RobolectricTestRunner::class)
class S3OnAndroidTest {
    private val server = MockWebServer().apply { start() }

    @After
    fun stop() = server.close()

    @Test
    fun `listing parses with the platform XML parser`() {
        server.enqueue(
            MockResponse
                .Builder()
                .body(
                    """<?xml version="1.0" encoding="UTF-8"?>
                    <ListBucketResult xmlns="http://s3.amazonaws.com/doc/2006-03-01/">
                      <Name>b</Name><Prefix>cam/</Prefix><KeyCount>1</KeyCount><IsTruncated>false</IsTruncated>
                      <Contents><Key>cam/a &amp; b.jpg</Key><LastModified>2026-12-25T08:00:00.123Z</LastModified>
                        <ETag>"0123456789abcdef0123456789abcdef"</ETag><Size>42</Size></Contents>
                    </ListBucketResult>""",
                ).build(),
        )
        val client =
            S3Client(S3Config(server.url("/").toString().trimEnd('/'), "nbg1", "b", Credentials("AKID", "secret")))

        val objects = client.list("cam/").toList()

        assertEquals(1, objects.size)
        assertEquals("cam/a & b.jpg", objects[0].key)
        assertEquals(42L, objects[0].size)
    }
}
