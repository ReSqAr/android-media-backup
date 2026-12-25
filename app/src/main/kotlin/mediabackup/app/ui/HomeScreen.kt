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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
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
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import mediabackup.app.work.FileProgress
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
    val thermal by vm.thermalStatus.collectAsState()
    var askMobile by remember { mutableStateOf(false) }
    val paused = config?.paused == true

    Column(Modifier.fillMaxSize().background(Page)) {
        TopBar("Originals", action = { IconButton(onClick = onDetails) { Icon(Icons.Menu, "Details") } })
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            (status as? HomeStatus.NeedsYou)?.let { NeedsYouBanner(it.attention, onSetup) }
            Hero(status, stickyCurrentFile(vm), vm)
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

/**
 * The file being uploaded, held across the moment between two files when none is:
 * it is cleared only after [CURRENT_FILE_GRACE_MS] with nothing uploading.
 */
@Composable
private fun stickyCurrentFile(vm: AppViewModel): Pair<String, Long>? {
    val uploading by vm.uploadingFile.collectAsState()
    var shown by remember { mutableStateOf(uploading) }
    LaunchedEffect(uploading) {
        if (uploading == null) delay(CURRENT_FILE_GRACE_MS)
        shown = uploading
    }
    return shown
}

private const val CURRENT_FILE_GRACE_MS = 3_000L

@Composable
private fun Hero(status: HomeStatus, current: Pair<String, Long>?, vm: AppViewModel) {
    val progress by vm.fileProgress.collectAsState()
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
        // Full width with centred text: old and new number stay centred while they cross-fade.
        Crossfade(status.missing.files, Modifier.fillMaxWidth(), animationSpec = tween(200), label = "missing") { n ->
            Text(
                count(n),
                Modifier.fillMaxWidth(),
                fontSize = 56.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-1.5).sp,
                textAlign = TextAlign.Center,
            )
        }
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
        Pill(pill, AccentSoft, AccentInk, icon)
        // The row stays while uploads run back to back; only the file name and size cross-fade.
        AnimatedVisibility(
            visible = status is HomeStatus.Uploading && current != null,
            enter = fadeIn() + expandVertically(),
            exit = fadeOut() + shrinkVertically(),
        ) {
            CurrentFileRow(current, progress)
        }
    }
}

/** The file being uploaded: progress ring, name, "sent of total". */
@Composable
internal fun CurrentFileRow(current: Pair<String, Long>?, progress: FileProgress?) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Page)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Ring, name and size belong to one file and cross-fade together; a new file starts empty.
        Crossfade(current, animationSpec = tween(250), label = "file") { file ->
            val live = progress?.takeIf { file != null && it.relPath == file.first }
            // No rewind: once the next file takes over the progress, this one keeps its last value
            // (full) while it fades out. Only a new report for this same file (a retry) can lower it.
            var sent by remember { mutableLongStateOf(0L) }
            LaunchedEffect(live) { if (live != null) sent = live.sent }
            val size = file?.second ?: 0L
            Row(verticalAlignment = Alignment.CenterVertically) {
                ProgressRing(sent.toFloat() / size.coerceAtLeast(1))
                Column(Modifier.padding(start = 12.dp).weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    Text(
                        file?.first?.substringAfterLast('/').orEmpty(),
                        fontSize = 14.sp,
                        lineHeight = 17.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    Text(
                        if (file == null) "" else progressOf(sent, size),
                        color = Muted,
                        fontSize = 12.sp,
                        lineHeight = 15.sp,
                        // Tabular digits: the line keeps its width while the numbers count up.
                        style =
                            androidx.compose.ui.text
                                .TextStyle(fontFeatureSettings = "tnum"),
                    )
                }
            }
        }
    }
}

/** Always "sent of total" ("0.0 of 5.2 MB" before the first bytes), so the line never changes shape. */
fun progressOf(sent: Long, total: Long): String {
    val gb = total >= 1L shl 30
    val unit = if (gb) (1L shl 30).toDouble() else (1L shl 20).toDouble()
    val format =
        if (gb) {
            "%.2f"
        } else if (total >= 100L shl 20) {
            "%.0f"
        } else {
            "%.1f"
        }
    val label = if (gb) "GB" else "MB"
    return "${String.format(java.util.Locale.ROOT, format, sent / unit)} of " +
        "${String.format(java.util.Locale.ROOT, format, total / unit)} $label"
}

/**
 * The share of the current file sent so far (mockup "ring with real progress"). Reports
 * arrive about once a second; the ring glides between them over the same second, so it
 * moves steadily instead of stepping.
 */
@Composable
private fun ProgressRing(fraction: Float) {
    val shown by animateFloatAsState(
        fraction.coerceIn(0f, 1f),
        animationSpec = tween(RING_GLIDE_MS, easing = LinearEasing),
        label = "ring",
    )
    Canvas(Modifier.size(40.dp)) {
        val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
        val inset = 3.dp.toPx() / 2 + 1.5.dp.toPx()
        val box = Size(size.width - 2 * inset, size.height - 2 * inset)
        drawArc(RingTrack, 0f, 360f, false, Offset(inset, inset), box, style = Stroke(width = 3.dp.toPx()))
        if (shown > 0f) drawArc(Accent, -90f, 360f * shown, false, Offset(inset, inset), box, style = stroke)
    }
}

private const val RING_GLIDE_MS = 1_000
private val RingTrack = Color(0xFFE8E3D9)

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
        horizontalAlignment = Alignment.CenterHorizontally,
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

/** Rounded so the text changes rarely: 1-min steps under 10 min, 5 under 1 h, 10 above. */
fun duration(sec: Long): String {
    val min = (sec + 30) / 60

    fun round(step: Long) = ((min + step / 2) / step) * step
    return when {
        min < 2 -> "1 min"
        min < 10 -> "$min min"
        min < 60 -> "${round(5)} min"
        min < 48 * 60 -> round(10).let { if (it % 60 == 0L) "${it / 60} h" else "${it / 60} h ${it % 60} min" }
        else -> "${(sec + 43_200) / 86_400} days"
    }
}
