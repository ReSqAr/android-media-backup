package mediabackup.app

import android.Manifest
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.PowerManager
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onRoot
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import mediabackup.app.data.Config
import mediabackup.app.data.ConfigStore
import mediabackup.app.data.TARGET_ID
import mediabackup.app.ui.AppViewModel
import mediabackup.app.ui.BackupTheme
import mediabackup.app.ui.HomeScreen
import mediabackup.app.ui.MainActivity
import mediabackup.app.ui.SetupScreen
import mediabackup.core.Comparison
import mediabackup.core.ConnectionResult
import mediabackup.core.FileRecord
import mediabackup.core.FileState
import mediabackup.core.HomeStatus
import mediabackup.core.Tally
import mediabackup.core.TargetMeta
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowNetworkCapabilities
import java.io.File
import kotlin.concurrent.thread

/**
 * The README's screenshots (docs/screenshots): the app as it normally looks, permissions
 * granted, sample data only. Regenerate with
 * `./gradlew :app:testDebugUnitTest --tests '*ReadmeScreenshotsTest*'` and copy
 * app/build/screens/readme-*.png over docs/screenshots/.
 *
 * One test on purpose, and a fresh activity after every change to the data: a screen reads
 * the database when it opens, and under Robolectric later changes don't always reach a screen
 * that is already open, nor does a second test in the same class start clean.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.Config(qualifiers = "w390dp-h844dp-xxhdpi")
class ReadmeScreenshotsTest {
    @get:Rule
    val compose = createEmptyComposeRule()

    private val app = ApplicationProvider.getApplicationContext<App>()
    private val graph get() = app.graph
    private val out = File("build/screens").apply { mkdirs() }
    private val current = "DCIM/Camera/PXL_20261118_164231571.jpg"

    @Test
    fun `readme screenshots`() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        shadowOf(app).grantPermissions(
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            Manifest.permission.ACCESS_MEDIA_LOCATION,
            Manifest.permission.POST_NOTIFICATIONS,
        )
        shadowOf(app.getSystemService(PowerManager::class.java)).setIgnoringBatteryOptimizations(app.packageName, true)
        // On Wi-Fi (unmetered), the normal case.
        val connectivity = app.getSystemService(ConnectivityManager::class.java)
        val wifi = ShadowNetworkCapabilities.newInstance()
        shadowOf(wifi).addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
        shadowOf(wifi).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        shadowOf(wifi).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadowOf(connectivity).setNetworkCapabilities(connectivity.activeNetwork, wifi)

        // Most of the camera folder is in the bucket; the rest is on its way.
        onIo {
            saveConfig()
            repeat(18_400) { graph.state.put(file(10_000 + it, FileState.Synced)) }
            repeat(1_412) { graph.state.put(file(50_000 + it, FileState.Pending)) }
            graph.state.put(FileRecord(TARGET_ID, current, 1, 2_831_155, 1_000, FileState.Uploading))
            graph.state.putMeta(
                TargetMeta(
                    TARGET_ID,
                    uploadBytesPerSec = 1_900_000,
                    lastUploadMs = System.currentTimeMillis() - 240_000,
                ),
            )
        }
        graph.progress.confirmed(current, 1_572_864, 2_831_155)
        shoot("readme-1-backing-up", expect = { it is HomeStatus.Uploading }) { HomeScreen(it, {}, {}, {}) }

        graph.progress.clear()
        onIo { graph.state.files(TARGET_ID).forEach { graph.state.put(it.copy(state = FileState.Synced)) } }
        shoot("readme-2-all-backed-up", expect = { it is HomeStatus.Complete }) { HomeScreen(it, {}, {}, {}) }

        shoot("readme-3-setup-folder", prepare = { vm ->
            vm.startSetup()
            vm.connection.value = ConnectionResult.Connected(0, listOf("archive/", "photos/"))
            vm.folders.value = listOf("archive/", "photos/pixel11/camera/", "photos/old-phone/")
        }) { SetupScreen(it, true, {}, initialStep = 2) }

        shoot("readme-4-setup-check", prepare = { vm ->
            vm.startSetup()
            vm.comparison.value =
                Comparison(Tally(19_847, 70_000_000_000), Tally(562, 2_400_000_000), Tally(3, 9_000_000))
        }) { SetupScreen(it, true, {}, initialStep = 4) }
    }

    /** Opens a fresh activity on the current data, lets [prepare] set view-model state, saves [content]. */
    private fun shoot(
        name: String,
        expect: (HomeStatus) -> Boolean = { true },
        prepare: (AppViewModel) -> Unit = {},
        content: @androidx.compose.runtime.Composable (AppViewModel) -> Unit,
    ) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var vm: AppViewModel
            scenario.onActivity { activity ->
                vm = ViewModelProvider(activity)[AppViewModel::class.java]
                prepare(vm)
                vm.refreshDevice()
                activity.setContent { BackupTheme { content(vm) } }
            }
            compose.waitForIdle()
            Thread.sleep(1_200) // the progress ring glides for a second
            compose.waitForIdle()
            check(expect(vm.home.value)) { "$name: home is ${vm.home.value}" }
            val bitmap = compose.onRoot().captureToImage().asAndroidBitmap()
            File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun onIo(block: () -> Unit) {
        var failure: Throwable? = null
        thread { runCatching(block).onFailure { failure = it } }.join()
        failure?.let { throw it }
    }

    private fun saveConfig() =
        graph.config.save(
            Config(
                "https://nbg1.your-objectstorage.com",
                "nbg1",
                "photos-bucket",
                "AKIAEXAMPLE",
                "",
                ConfigStore.DEFAULT_FOLDER,
                "photos/pixel11/camera/",
                requireCharging = false,
                paused = false,
                setupAtMs = 1,
            ),
        )

    private fun file(i: Int, state: FileState) =
        FileRecord(TARGET_ID, "DCIM/Camera/PXL_2026${"%06d".format(i)}.jpg", i.toLong(), 3_600_000, 1_000L + i, state)
}
