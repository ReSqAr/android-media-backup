/*
 * Details and the failed-files page (mockups rev 2).
 *
 * ```text
 *   Details   FILES     backed up · to upload · checking with bucket · failed ›
 *             BACKUP    destination › (setup) · only while charging · pause when warm · pause
 *             ACTIVITY  recent events, export log
 *             verify against the bucket · remove this backup
 *   Failed    chips per reason · one row per file with Retry · Copy list / Retry all
 * ```
 *
 * Failed files have their own page so a long list never pushes the settings
 * out of reach.
 */
package mediabackup.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import mediabackup.core.FailureKind
import mediabackup.core.FileState
import mediabackup.core.Tally

@Composable
fun DetailsScreen(vm: AppViewModel, onBack: () -> Unit, onFailed: () -> Unit, onSetup: () -> Unit) {
    val summary by vm.summary.collectAsState()
    val config by vm.config.collectAsState()
    val events by vm.events.collectAsState()
    val context = LocalContext.current
    val toUpload = summary[FileState.Pending] + summary[FileState.Uploading]

    Column(Modifier.fillMaxSize().background(Page)) {
        TopBar("Details", onBack)
        LazyColumn(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            item {
                SectionLabel("Files")
                Section(
                    listOf(
                        { ValueRow("Backed up", tally(summary[FileState.Synced])) },
                        { ValueRow("To upload", tally(toUpload)) },
                        { ValueRow("Checking with bucket", count(summary[FileState.Dirty].files)) },
                        {
                            val failed = summary[FileState.Failed].files
                            ValueRow(
                                "Failed",
                                count(failed),
                                valueColor = if (failed > 0) Bad else Color.Unspecified,
                                onClick = if (failed > 0) onFailed else null,
                            )
                        },
                    ),
                )
                SectionLabel("Backup")
                config?.let { c ->
                    Section(
                        listOf(
                            {
                                LinkRow(
                                    "Destination",
                                    "${c.endpoint.substringAfter("://").substringBefore('.')} · ${c.bucket} · " +
                                        c.prefix.ifEmpty { "(bucket root)" },
                                    onSetup,
                                )
                            },
                            {
                                ToggleRow(
                                    "Only while charging",
                                    "Wi-Fi is always required",
                                    c.requireCharging,
                                    vm::setRequireCharging,
                                )
                            },
                            {
                                ToggleRow(
                                    "Pause when the phone is warm",
                                    "Resumes when it cools down",
                                    c.pauseWhenWarm,
                                    vm::setPauseWhenWarm,
                                )
                            },
                            { ToggleRow("Pause backup", null, c.paused) { vm.setPaused(it) } },
                        ),
                    )
                }
                SectionLabel("Activity") {
                    TextButton(onClick = { vm.exportLog { context.startActivity(it) } }) { Text("Export log") }
                }
            }
            val recent = events.take(30)
            if (recent.isEmpty()) {
                item { Section(listOf { Text("Nothing yet.", Modifier.padding(vertical = 14.dp), color = Muted) }) }
            } else {
                item {
                    Section(
                        recent.map { event ->
                            {
                                Row(Modifier.padding(vertical = 10.dp)) {
                                    Text(clock(event.ts), Modifier.width(56.dp), color = Muted, fontSize = 14.sp)
                                    Text(event.message, fontSize = 14.sp, maxLines = 3)
                                }
                            }
                        },
                    )
                }
            }
            item {
                OutlinedButton(
                    onClick = vm::verify,
                    Modifier.fillMaxWidth().padding(top = 20.dp).height(52.dp),
                    shape = CircleShape,
                ) { Text("Verify everything against the bucket", color = Color.Black) }
                RemoveBackup(vm::removeBackup)
            }
        }
    }
}

@Composable
private fun RemoveBackup(onConfirm: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    TextButton(onClick = { asking = true }, Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        Text("Remove this backup", color = Bad)
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Remove this backup?") },
            text = {
                Text(
                    "Backing up stops and the app forgets the bucket, folder and keys. " +
                        "Nothing in the bucket is deleted. You can set up a new backup afterwards.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    onConfirm()
                }) { Text("Remove", color = Bad) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
        )
    }
}

@Composable
fun FailedScreen(vm: AppViewModel, onBack: () -> Unit) {
    val failed by vm.failed.collectAsState()
    val kinds by vm.failedKinds.collectAsState()
    var filter by remember { mutableStateOf<FailureKind?>(null) }
    val shown = failed.filter { filter == null || (it.failureKind ?: FailureKind.Unreadable) == filter }
    val clipboard = LocalClipboardManager.current

    Column(Modifier.fillMaxSize().background(Page)) {
        TopBar("${count(failed.size)} failed", onBack)
        Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Text(
                "These were tried several times and stopped. Everything else keeps backing up.",
                color = Muted,
                fontSize = 15.sp,
            )
            Row(
                Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Chip("All ${failed.size}", filter == null) { filter = null }
                kinds.forEach { (kind, n) -> Chip("${kind.short()} · $n", filter == kind) { filter = kind } }
            }
            if (shown.isEmpty()) {
                Text("No failed files.", color = Muted)
            }
            LazyColumn(
                Modifier
                    .clip(
                        androidx.compose.foundation.shape
                            .RoundedCornerShape(16.dp),
                    ).background(Color.White),
            ) {
                items(shown, key = { it.relPath }) { file ->
                    Row(
                        Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(file.relPath.substringAfterLast('/'), fontSize = 15.sp, maxLines = 1)
                            Text(
                                (file.failureKind ?: FailureKind.Unreadable).long(),
                                color = Muted,
                                fontSize = 13.sp,
                            )
                        }
                        TextButton(onClick = { vm.retry(file) }) { Text("Retry") }
                    }
                    HorizontalDivider(color = Line)
                }
            }
        }
        if (failed.isNotEmpty()) {
            BottomButtons {
                Secondary("Copy list") {
                    clipboard.setText(
                        AnnotatedString(shown.joinToString("\n") { "${it.relPath}\t${it.lastError.orEmpty()}" }),
                    )
                }
                Primary("Retry all ${shown.size}") { vm.retryFailed(filter) }
            }
        }
    }
}

@Composable
private fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    Text(
        text,
        Modifier
            .clip(CircleShape)
            .background(if (selected) Color(0xFF1C1B1F) else Color.White)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        color = if (selected) Color.White else Color.Black,
        fontSize = 14.sp,
    )
}

private fun FailureKind.short() =
    when (this) {
        FailureKind.Unreadable -> "Can't read"
        FailureKind.Rejected -> "Rejected"
        FailureKind.NameTooLong -> "Name too long"
    }

private fun FailureKind.long() =
    when (this) {
        FailureKind.Unreadable -> "Can't read the file on the phone"
        FailureKind.Rejected -> "The bucket kept rejecting the checksum"
        FailureKind.NameTooLong -> "Name too long for a bucket key"
    }

private operator fun Tally.plus(other: Tally) = Tally(files + other.files, bytes + other.bytes)

private fun tally(t: Tally) = "${count(t.files)} · ${bytes(t.bytes)}"
