/*
 * Home (mockups rev 2): one hero card driven by [HomeStatus].
 *
 * ```text
 *   NeedsYou   amber banner with its fix, then the missing count
 *   Complete   green tick, "Everything is backed up", last upload
 *   otherwise  "Not in your bucket yet" N · bytes, a pill saying why/when,
 *              the file being uploaded
 * ```
 *
 * Below: backed-up and failed tiles (failed opens its page), the phone's
 * temperature, and Pause / Back up now. Back up now on mobile data asks first.
 */
package mediabackup.app.ui

import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import mediabackup.core.Attention
import mediabackup.core.FileState
import mediabackup.core.HomeStatus
import mediabackup.core.Tally
import java.text.NumberFormat

@Composable
fun HomeScreen(vm: AppViewModel, onDetails: () -> Unit, onFailed: () -> Unit, onSetup: () -> Unit) {
    val status by vm.home.collectAsState()
    val summary by vm.summary.collectAsState()
    val config by vm.config.collectAsState()
    val files by vm.files.collectAsState()
    val thermal by vm.thermalStatus.collectAsState()
    var askMobile by remember { mutableStateOf(false) }
    val paused = config?.paused == true

    Column(Modifier.fillMaxSize().background(Page)) {
        TopBar("Camera backup", action = { IconButton(onClick = onDetails) { Icon(Icons.Menu, "Details") } })
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            (status as? HomeStatus.NeedsYou)?.let { NeedsYouBanner(it.attention, onSetup) }
            Hero(status, files.firstOrNull { it.state == FileState.Uploading.name }?.let { it.relPath to it.size }, vm)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tile(count(summary[FileState.Synced].files), "backed up", Modifier.weight(1f))
                val failed = summary[FileState.Failed].files
                Tile(
                    count(failed),
                    "failed",
                    Modifier.weight(1f),
                    color = if (failed > 0) Bad else Color.Unspecified,
                    onClick = if (failed > 0) onFailed else null,
                )
            }
            Row(Modifier.padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Thermometer, null, Modifier.size(16.dp), tint = Muted)
                Text(
                    thermalText(thermal, config?.pauseWhenWarm != false),
                    Modifier.padding(start = 6.dp),
                    color = Muted,
                    fontSize = 14.sp,
                )
            }
        }
        BottomButtons {
            when {
                paused && summary[FileState.Synced].files == 0 && status !is HomeStatus.Complete -> {
                    Primary("Start backup") { vm.startBackup() }
                }

                else -> {
                    Secondary(if (paused) "Resume" else "Pause") { vm.setPaused(!paused) }
                    Primary("Back up now") { if (vm.isMetered()) askMobile = true else vm.backUpNow() }
                }
            }
        }
    }
    if (askMobile) MobileDataSheet(status.missing, onUpload = vm::backUpNow, onDismiss = { askMobile = false })
}

@Composable
private fun NeedsYouBanner(attention: Attention, onSetup: () -> Unit) {
    val context = LocalContext.current
    val openAppSettings = {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
        )
    }
    val (label, action) =
        when (attention) {
            is Attention.PermissionMissing, Attention.BatteryRestricted -> "Open settings" to openAppSettings
            Attention.Credentials -> "Check setup" to onSetup
            is Attention.ClockSkew -> "Date & time" to { context.startActivity(Intent(Settings.ACTION_DATE_SETTINGS)) }
            else -> null to null
        }
    Banner(attention.describe(), WarnSoft, Warn, Icons.Alert, label, action)
}

@Composable
private fun Hero(status: HomeStatus, current: Pair<String, Long>?, vm: AppViewModel) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Color.White)
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (status is HomeStatus.Complete) {
            Box(Modifier.size(64.dp).clip(CircleShape).background(GoodSoft), contentAlignment = Alignment.Center) {
                Icon(Icons.Check, null, Modifier.size(32.dp), tint = Good)
            }
            Text("Everything is backed up", fontSize = 22.sp, fontWeight = FontWeight.Medium)
            Text(
                "${count(status.backedUp.files)} photos and videos · ${bytes(status.backedUp.bytes)}\n" +
                    "Last upload ${time(status.lastUploadMs)}",
                color = Muted,
                textAlign = TextAlign.Center,
            )
            return@Column
        }
        Text("Not in your bucket yet", color = Muted, fontSize = 15.sp)
        Text(count(status.missing.files), fontSize = 56.sp, fontWeight = FontWeight.Bold, letterSpacing = (-1.5).sp)
        Text("photos and videos · ${bytes(status.missing.bytes)}", color = Muted, fontSize = 15.sp)
        val (pill, icon) =
            when (status) {
                is HomeStatus.Uploading -> {
                    val network = if (vm.isMetered()) "On mobile data" else "On Wi-Fi"
                    (status.etaSec?.let { "$network · about ${duration(it)} left" } ?: "$network · uploading") to
                        Icons.Up
                }

                is HomeStatus.Waiting -> {
                    status.reason.replaceFirstChar { it.uppercase() } to Icons.Pause
                }

                is HomeStatus.Paused -> {
                    "Paused" to Icons.Pause
                }

                is HomeStatus.Queued -> {
                    "Starting soon" to Icons.Up
                }

                is HomeStatus.NeedsYou -> {
                    "Stopped until this is fixed" to Icons.Alert
                }

                is HomeStatus.Complete -> {
                    error("handled above")
                }
            }
        Pill(pill, AccentSoft, Accent, icon)
        if (status is HomeStatus.Uploading && current != null) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Page)
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Photo, null, Modifier.size(28.dp), tint = Muted)
                Column(Modifier.padding(start = 12.dp).weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(current.first.substringAfterLast('/'), fontSize = 14.sp, maxLines = 1)
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(bytes(current.second), color = Muted, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun Tile(
    value: String,
    label: String,
    modifier: Modifier,
    color: Color = Color.Unspecified,
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color.White)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(14.dp),
    ) {
        Text(value, fontSize = 22.sp, fontWeight = FontWeight.Medium, color = color)
        Text(label, color = Muted, fontSize = 13.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MobileDataSheet(missing: Tally, onUpload: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss, containerColor = Color.White) {
        Column(
            Modifier.padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("You're on mobile data", fontSize = 22.sp, fontWeight = FontWeight.Medium)
            Text(
                "Backups normally wait for Wi-Fi. Uploading now sends ${count(missing.files)} photos and videos " +
                    "(${bytes(missing.bytes)}) over mobile data.",
                color = Muted,
            )
            BottomButtons {
                Primary("Upload ${bytes(missing.bytes)} now") {
                    onDismiss()
                    onUpload()
                }
            }
            TextButton(onClick = onDismiss, Modifier.fillMaxWidth()) { Text("Wait for Wi-Fi") }
        }
    }
}

private fun thermalText(status: Int, pauseWhenWarm: Boolean): String =
    when {
        status < PowerManager.THERMAL_STATUS_LIGHT -> "Phone temperature normal"
        status < PowerManager.THERMAL_STATUS_MODERATE -> "Phone is a little warm"
        pauseWhenWarm -> "Phone is warm · uploads pause until it cools down"
        else -> "Phone is warm"
    }

fun count(n: Int): String = NumberFormat.getIntegerInstance().format(n)

fun duration(sec: Long): String =
    when {
        sec < 90 -> "1 min"
        sec < 3600 -> "${(sec + 30) / 60} min"
        sec < 48 * 3600 -> "${sec / 3600} h ${(sec % 3600) / 60} min"
        else -> "${(sec + 43_200) / 86_400} days"
    }
