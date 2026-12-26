/*
 * The location guarantee on a real device (design §8.2, success criterion S3):
 * a camera photo owned by *another* app, carrying GPS EXIF, must reach the
 * uploader byte for byte. Android redacts location for apps without
 * ACCESS_MEDIA_LOCATION + setRequireOriginal, so a byte comparison catches it.
 *
 * ```text
 *   test app: JPEG + GPS ──stdin──> shell: cat > DCIM/Camera/…  (owner = shell, not us)
 *   MediaStoreSource.scan → open → bytes == original, GPS readable
 * ```
 *
 * Needs a device or emulator: `./gradlew :app:connectedDebugAndroidTest`.
 */
package mediabackup.app

import android.Manifest
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import mediabackup.app.media.MediaStoreSource
import mediabackup.core.Target
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class LocationBytesTest {
    @get:Rule
    val permissions: GrantPermissionRule =
        GrantPermissionRule.grant(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
        )

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val name = "backup_test_${System.currentTimeMillis()}.jpg"
    private val path = "/sdcard/DCIM/Camera/$name"

    @After
    fun cleanup() {
        shell("rm -f $path")
        scan()
    }

    @Test
    fun aPhotoOfAnotherAppIsReadWithItsLocation() {
        val original = jpegWithLocation()
        writeAsShell(original)
        scan()

        val source = MediaStoreSource(context)
        val target = Target(1, "DCIM/Camera/", "")
        val file = source.scan(target).first { it.relPath == name }
        val read = ByteArray(file.size.toInt())
        source.open(target, file.mediaId).use { input ->
            var position = 0
            while (position < read.size) {
                val n = input.read(position.toLong(), read, position, read.size - position)
                check(n > 0)
                position += n
            }
        }

        assertArrayEquals(original, read)
        assertNotNull(ExifInterface(ByteArrayInputStream(read)).latLong)
    }

    private fun jpegWithLocation(): ByteArray {
        val file = File(context.cacheDir, name)
        file.outputStream().use {
            Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it)
        }
        ExifInterface(file.path).apply {
            setLatLong(49.4521, 11.0767)
            saveAttributes()
        }
        return file.readBytes().also { file.delete() }
    }

    private fun writeAsShell(bytes: ByteArray) {
        val (stdout, stdin) = instrumentation.uiAutomation.executeShellCommandRw("dd of=$path")
        ParcelFileDescriptor.AutoCloseOutputStream(stdin).use { it.write(bytes) }
        ParcelFileDescriptor.AutoCloseInputStream(stdout).use { it.readBytes() }
    }

    private fun shell(command: String) =
        ParcelFileDescriptor.AutoCloseInputStream(instrumentation.uiAutomation.executeShellCommand(command)).use {
            it.readBytes()
        }

    private fun scan() {
        val done = CountDownLatch(1)
        MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf("image/jpeg")) { _, _ -> done.countDown() }
        done.await(10, TimeUnit.SECONDS)
    }
}
