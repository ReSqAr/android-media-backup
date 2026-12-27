package mediabackup.app

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import mediabackup.app.data.Config
import mediabackup.app.data.ConfigStore
import mediabackup.app.data.EventEntity
import mediabackup.app.data.TARGET_ID
import mediabackup.app.ui.ActivityScreen
import mediabackup.app.ui.AppViewModel
import mediabackup.app.ui.BackupTheme
import mediabackup.app.ui.CurrentFileRow
import mediabackup.app.ui.DetailsScreen
import mediabackup.app.ui.FailedScreen
import mediabackup.app.ui.HomeScreen
import mediabackup.app.ui.MainActivity
import mediabackup.app.ui.SetupScreen
import mediabackup.app.work.FileProgress
import mediabackup.core.Comparison
import mediabackup.core.ConnectionResult
import mediabackup.core.FailureKind
import mediabackup.core.FileRecord
import mediabackup.core.FileState
import mediabackup.core.Level
import mediabackup.core.Tally
import mediabackup.core.TargetMeta
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Renders every screen with plausible data: a smoke test that each composes,
 * and PNGs in build/screens for looking at the layout without a phone.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@org.robolectric.annotation.Config(qualifiers = "w390dp-h844dp-xxhdpi")
class ScreensTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val out = File("build/screens").apply { mkdirs() }

    companion object {
        init {
            WorkManagerTestInitHelper.initializeTestWorkManager(ApplicationProvider.getApplicationContext())
        }
    }

    @Before
    fun seed() = kotlin.concurrent.thread { seedData() }.join()

    private fun seedData() {
        val graph = ApplicationProvider.getApplicationContext<App>().graph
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

        fun rec(i: Int, state: FileState, size: Long, kind: FailureKind? = null) =
            FileRecord(
                TARGET_ID,
                "DCIM/Camera/PXL_20261103_1815${"%05d".format(i)}.jpg",
                i.toLong(),
                size,
                1_000L + i,
                state,
                failureKind = kind,
            )
        repeat(40) { graph.state.put(rec(it, FileState.Synced, 4_000_000)) }
        repeat(12) { graph.state.put(rec(100 + it, FileState.Pending, 30_000_000)) }
        repeat(5) { graph.state.put(rec(200 + it, FileState.Failed, 3_000_000, FailureKind.Unreadable)) }
        repeat(2) { graph.state.put(rec(300 + it, FileState.Failed, 3_000_000, FailureKind.Rejected)) }
        graph.state.putMeta(
            TargetMeta(
                TARGET_ID,
                uploadBytesPerSec = 2_000_000,
                lastUploadMs =
                    System.currentTimeMillis() - 1498 * 60_000,
                lastDrainSuccessMs =
                    System.currentTimeMillis() - 1498 * 60_000,
            ),
        )
        val now = System.currentTimeMillis()

        fun event(ago: Long, level: Level, kind: String, message: String) =
            graph.db.dao().insertEvent(
                EventEntity(ts = now - ago * 60_000, level = level.name, kind = kind, message = message),
            )
        event(3000, Level.Info, "reconcile", "listed 13821 objects under 'photos/pixel11/camera/'")
        event(1500, Level.Info, "drain", "started (Background, app 0.4.2, thermal status 0)")
        event(1500, Level.Info, "upload", "photos/pixel11/camera/PXL_20261225_171158204.jpg (3565158 B)")
        event(1499, Level.Warn, "upload", "photos/pixel11/camera/PXL_20261225_171021930.mp4: Ambiguous(put: reset)")
        event(1498, Level.Info, "upload", "photos/pixel11/camera/PXL_20261225_171021930.mp4 (29255270 B)")
        event(1498, Level.Info, "drain", "all files synced")
        event(2, Level.Info, "drain", "started (Background, app 0.4.2, thermal status 0)")
        event(2, Level.Info, "drain", "ended early: waiting for Wi-Fi")
    }

    private fun shoot(name: String, content: @androidx.compose.runtime.Composable (AppViewModel) -> Unit) {
        val vm = ViewModelProvider(rule.activity)[AppViewModel::class.java]
        rule.runOnUiThread { rule.activity.setContent { BackupTheme { content(vm) } } }
        rule.waitForIdle()
        Thread.sleep(300)
        rule.waitForIdle()
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        File(out, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        assertTrue(bitmap.width > 0)
    }

    @Test
    fun `every screen renders`() {
        shoot("1-home") { HomeScreen(it, {}, {}, {}) }
        shoot("1b-current-file") {
            androidx.compose.foundation.layout.Column(
                androidx.compose.ui.Modifier
                    .padding(16.dp),
                verticalArrangement =
                    androidx.compose.foundation.layout.Arrangement
                        .spacedBy(12.dp),
            ) {
                CurrentFileRow(
                    "DCIM/Camera/PXL_20261118_164231571.jpg" to 2_831_155L,
                    FileProgress("DCIM/Camera/PXL_20261118_164231571.jpg", 1_572_864, 2_831_155),
                )
                CurrentFileRow(
                    "DCIM/Camera/PXL_20261119_175206392.mp4" to 503_316_480L,
                    FileProgress("DCIM/Camera/PXL_20261119_175206392.mp4", 220_200_960, 503_316_480),
                )
            }
        }
        shoot("2-details") { DetailsScreen(it, {}, {}, {}, {}) }
        shoot("2b-activity") { ActivityScreen(it) {} }
        shoot("3-failed") { FailedScreen(it) {} }
        val vm = ViewModelProvider(rule.activity)[AppViewModel::class.java]
        vm.startSetup()
        vm.connection.value = ConnectionResult.Connected(0, listOf("archive/", "photos/"))
        shoot("4-setup1") { SetupScreen(it, true, {}) }
        vm.folders.value = listOf("archive/", "photos/pixel11/camera/", "photos/old-phone/")
        shoot("5-setup2") { SetupScreen(it, true, {}, initialStep = 2) }
        shoot("6-setup3") { SetupScreen(it, true, {}, initialStep = 3) }
        vm.comparison.value = Comparison(Tally(19_847, 70_000_000_000), Tally(562, 2_400_000_000), Tally(3, 9_000_000))
        shoot("7-setup4") { SetupScreen(it, true, {}, initialStep = 4) }
    }
}
