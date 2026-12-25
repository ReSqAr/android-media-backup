/*
 * Three screens: setup (also used to edit the configuration), home (the
 * target card) and details. Navigation is a single state variable.
 */
package mediabackup.app.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import mediabackup.core.Attention
import mediabackup.core.FileState

private enum class Screen { Setup, Home, Details }

private val RUNTIME_PERMISSIONS =
    arrayOf(
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
        Manifest.permission.ACCESS_MEDIA_LOCATION,
        Manifest.permission.POST_NOTIFICATIONS,
    )

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme { Surface(Modifier.fillMaxSize().safeDrawingPadding()) { AppScreen(vm) } } }
    }

    override fun onResume() {
        super.onResume()
        vm.onResume()
    }
}

@Composable
private fun AppScreen(vm: AppViewModel) {
    val config by vm.config.collectAsState()
    var screen by rememberSaveable { mutableStateOf(if (config == null) Screen.Setup else Screen.Home) }
    if (config == null) screen = Screen.Setup
    val busy by vm.busy.collectAsState()
    val message by vm.message.collectAsState()
    Column(Modifier.fillMaxSize()) {
        busy?.let {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(it, Modifier.padding(horizontal = 16.dp))
        }
        when (screen) {
            Screen.Setup -> SetupScreen(vm, onDone = { screen = Screen.Home })
            Screen.Home -> HomeScreen(vm, onDetails = { screen = Screen.Details })
            Screen.Details -> DetailsScreen(vm, onBack = { screen = Screen.Home }, onEdit = { screen = Screen.Setup })
        }
    }
    message?.let {
        AlertDialog(
            onDismissRequest = { vm.message.value = null },
            confirmButton = { TextButton(onClick = { vm.message.value = null }) { Text("OK") } },
            text = { Text(it) },
        )
    }
}

@Composable
private fun SetupScreen(vm: AppViewModel, onDone: () -> Unit) {
    var form by remember { mutableStateOf(vm.formFromConfig()) }
    val editing = vm.config.collectAsState().value != null
    Column(
        Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Bucket", style = MaterialTheme.typography.titleLarge)
        Field("Endpoint", form.endpoint) { form = form.copy(endpoint = it) }
        Field("Region", form.region) { form = form.copy(region = it) }
        Field("Bucket", form.bucket) { form = form.copy(bucket = it) }
        Field("Access key", form.accessKeyId) { form = form.copy(accessKeyId = it) }
        OutlinedTextField(
            value = form.secret,
            onValueChange = { form = form.copy(secret = it) },
            label = { Text(if (editing) "Secret key (leave empty to keep)" else "Secret key") },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Text("Camera folder (DCIM/Camera/) is mirrored to", style = MaterialTheme.typography.titleMedium)
        Field("Prefix, e.g. phones/pixel11/camera/", form.prefix) { form = form.copy(prefix = it) }
        Row {
            Checkbox(form.requireCharging, { form = form.copy(requireCharging = it) })
            Text("Only upload while charging", Modifier.padding(top = 12.dp))
        }
        PermissionButtons()
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.testConnection(form) }) { Text("Test connection") }
            Button(onClick = { vm.saveSetup(form, onDone) }) { Text("Save and compare") }
        }
        Text(
            "Saving keeps the backup paused and compares your photos with the bucket, so you can check the prefix " +
                "before anything is uploaded.",
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun Field(label: String, value: String, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, modifier = Modifier.fillMaxWidth())

@Composable
private fun PermissionButtons() {
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    val context = androidx.compose.ui.platform.LocalContext.current
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { launcher.launch(RUNTIME_PERMISSIONS) }) { Text("Grant permissions") }
        OutlinedButton(onClick = {
            context.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
            )
        }) { Text("Battery: Unrestricted") }
    }
}

@Composable
private fun HomeScreen(vm: AppViewModel, onDetails: () -> Unit) {
    val summary by vm.summary.collectAsState()
    val meta by vm.meta.collectAsState()
    val attention by vm.attention.collectAsState()
    val config by vm.config.collectAsState()
    val draining by vm.draining.collectAsState()
    val files by vm.files.collectAsState()
    var confirmMobile by remember { mutableStateOf(false) }
    val waiting = summary[FileState.Pending].let { p -> p.copy(files = p.files + summary[FileState.Dirty].files) }

    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(config?.prefix?.ifEmpty { "(bucket root)" } ?: "", style = MaterialTheme.typography.titleMedium)
                Text("${summary[FileState.Synced].files} photos and videos backed up")
                Text("${waiting.files} to upload (${bytes(waiting.bytes)})")
                files.firstOrNull { it.state == FileState.Uploading.name }?.let { Text("Uploading ${it.relPath}") }
                if (draining) Text("Working…", style = MaterialTheme.typography.bodySmall)
                Text(
                    "Last complete backup: ${time(meta.lastDrainSuccessMs)}",
                    style = MaterialTheme.typography.bodySmall,
                )
                attention.firstOrNull()?.let {
                    HorizontalDivider()
                    Text(it.describe(), color = MaterialTheme.colorScheme.error)
                }
                if (attention.any { it is Attention.PermissionMissing || it is Attention.BatteryRestricted }) {
                    PermissionButtons()
                }
            }
        }
        if (config?.paused == true) {
            Button(onClick = { vm.setPaused(false) }) { Text("Start backup") }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = { if (vm.isMetered()) confirmMobile = true else vm.backUpNow() }) { Text("Back up now") }
            OutlinedButton(onClick = onDetails) { Text("Details") }
        }
    }
    if (confirmMobile) {
        AlertDialog(
            onDismissRequest = { confirmMobile = false },
            title = { Text("You're on mobile data") },
            text = { Text("Upload ${waiting.files} items (${bytes(waiting.bytes)}) now?") },
            confirmButton = {
                TextButton(onClick = {
                    confirmMobile = false
                    vm.backUpNow()
                }) { Text("Upload now") }
            },
            dismissButton = { TextButton(onClick = { confirmMobile = false }) { Text("Wait for Wi-Fi") } },
        )
    }
}

@Composable
private fun RemoveBackupButton(onConfirm: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    TextButton(onClick = { asking = true }) { Text("Remove this backup", color = MaterialTheme.colorScheme.error) }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Remove this backup?") },
            text = {
                Text(
                    "Backing up stops and the app forgets the bucket, prefix and keys. " +
                        "Nothing in the bucket is deleted. You can set up a new backup afterwards.",
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    asking = false
                    onConfirm()
                }) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun DetailsScreen(vm: AppViewModel, onBack: () -> Unit, onEdit: () -> Unit) {
    val summary by vm.summary.collectAsState()
    val attention by vm.attention.collectAsState()
    val config by vm.config.collectAsState()
    val files by vm.files.collectAsState()
    val events by vm.events.collectAsState()
    val context = androidx.compose.ui.platform.LocalContext.current
    LazyColumn(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onBack) { Text("Back") }
                OutlinedButton(onClick = onEdit) { Text("Edit setup") }
                OutlinedButton(onClick = { vm.setPaused(config?.paused != true) }) {
                    Text(if (config?.paused == true) "Resume" else "Pause")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = vm::verify) { Text("Verify") }
                OutlinedButton(onClick = { vm.exportLog { context.startActivity(it) } }) { Text("Export log") }
            }
            RemoveBackupButton(onConfirm = vm::removeBackup)
        }
        item { Text("Files", style = MaterialTheme.typography.titleMedium) }
        items(FileState.entries) { state -> Text("$state: ${summary[state].files} (${bytes(summary[state].bytes)})") }
        item { Text("Needs attention", style = MaterialTheme.typography.titleMedium) }
        if (attention.isEmpty()) item { Text("Nothing.") }
        items(attention) { Text("• " + it.describe()) }
        items(files.filter { it.state == FileState.Failed.name }) { file ->
            Row {
                Text("${file.relPath}: ${file.lastError}", Modifier.weight(1f))
                TextButton(onClick = { vm.retry(file) }) { Text("Retry") }
            }
        }
        item {
            Text("Configuration", style = MaterialTheme.typography.titleMedium)
            config?.let {
                Text(
                    "${it.endpoint} · ${it.bucket}\n${it.folder} → ${it.prefix}\nCharging required: ${it.requireCharging}",
                )
            }
            Text("Event log", style = MaterialTheme.typography.titleMedium)
        }
        items(events) { Text("${time(it.ts)} ${it.kind} ${it.message}", style = MaterialTheme.typography.bodySmall) }
    }
}
