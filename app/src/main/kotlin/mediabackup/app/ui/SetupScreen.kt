/*
 * Setup in four steps (mockups rev 2, design §8.3). Each step shows the result
 * of a check in the view model; nothing is uploaded before step 4's
 * "Start backup".
 *
 * ```text
 *   1 Connect      endpoint, bucket, keys  → connect()  → Connected | problem shown
 *   2 Folder       browse the bucket's folders, or "New folder…"; key preview
 *   3 Permissions  all photos, location (required), notifications, battery
 *   4 Check        compare()  → already there / to upload / different → Start backup
 * ```
 *
 * Also used to change an existing setup: the secret may stay empty to keep it.
 */
package mediabackup.app.ui

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import mediabackup.core.ConnectionProblem
import mediabackup.core.ConnectionResult
import mediabackup.core.FolderCheck
import mediabackup.core.checkFolder
import mediabackup.core.regionFromEndpoint

private const val STEPS = 4
private const val EXAMPLE_NAME = "PXL_20261225_093012345.jpg"

@Composable
fun SetupScreen(vm: AppViewModel, canLeave: Boolean, onDone: () -> Unit, initialStep: Int = 1) {
    var step by rememberSaveable { mutableIntStateOf(initialStep) }
    BackHandler(enabled = step > 1 || canLeave) { if (step > 1) step-- else onDone() }
    Column(Modifier.fillMaxSize().background(Color.White)) {
        Row(
            Modifier.padding(start = 20.dp, end = 20.dp, top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            repeat(STEPS) { i ->
                Box(
                    Modifier
                        .weight(1f)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(if (i < step) Accent else Line),
                )
            }
        }
        Row(Modifier.padding(start = 20.dp, end = 8.dp, top = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "STEP $step OF $STEPS",
                Modifier.weight(1f),
                color = Muted,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
            )
            if (canLeave && step == 1) TextButton(onClick = onDone) { Text("Cancel") }
        }
        when (step) {
            1 -> {
                ConnectStep(vm, onNext = { step = 2 })
            }

            2 -> {
                FolderStep(vm, onNext = { step = 3 })
            }

            3 -> {
                PermissionStep(vm, onNext = { step = 4 })
            }

            else -> {
                CheckStep(vm, onStart = onDone, onOtherFolder = {
                    vm.comparison.value = null
                    step = 2
                })
            }
        }
    }
}

@Composable
private fun Heading(title: String, text: String) {
    Text(title, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), fontSize = 26.sp, fontWeight = FontWeight.Medium)
    Text(text, Modifier.padding(horizontal = 20.dp).padding(bottom = 16.dp), color = Muted, fontSize = 15.sp)
}

@Composable
private fun ConnectStep(vm: AppViewModel, onNext: () -> Unit) {
    val form by vm.form.collectAsState()
    val connection by vm.connection.collectAsState()
    val busy by vm.busy.collectAsState()
    val editing = vm.config.collectAsState().value != null
    val derivedRegion = regionFromEndpoint(form.endpoint)
    Column(Modifier.fillMaxSize()) {
        Heading("Connect your bucket", "Any S3-compatible storage. The secret key stays encrypted on this phone.")
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Field("Endpoint", form.endpoint, KeyboardType.Uri) {
                vm.form.value = form.copy(endpoint = it, region = regionFromEndpoint(it) ?: form.region)
            }
            if (derivedRegion == null) Field("Region", form.region) { vm.form.value = form.copy(region = it) }
            Field("Bucket", form.bucket) { vm.form.value = form.copy(bucket = it) }
            Field("Access key", form.accessKeyId) { vm.form.value = form.copy(accessKeyId = it) }
            OutlinedTextField(
                form.secret,
                { vm.form.value = form.copy(secret = it) },
                label = { Text(if (editing) "Secret key (leave empty to keep)" else "Secret key") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
            )
            when (val c = connection) {
                is ConnectionResult.Connected -> {
                    Banner("Connected · region ${form.region} · clock in sync", GoodSoft, Good, Icons.Check)
                }

                is ConnectionResult.Problem -> {
                    Banner(c.kind.describe(), WarnSoft, Warn, Icons.Alert)
                }

                null -> {
                    Unit
                }
            }
        }
        val ready =
            form.endpoint.isNotBlank() && form.bucket.isNotBlank() && form.accessKeyId.isNotBlank() &&
                (form.secret.isNotBlank() || editing)
        BottomButtons { Primary("Continue", enabled = ready && busy == null) { vm.connect(onNext) } }
    }
}

private fun ConnectionProblem.describe() =
    when (this) {
        ConnectionProblem.Unreachable -> "Can't reach the endpoint. Check the address and the network."
        ConnectionProblem.Credentials -> "The bucket rejected the access key or secret."
        ConnectionProblem.BucketNotFound -> "There is no bucket with this name at this endpoint."
        ConnectionProblem.ClockSkew -> "The phone's clock is off. Set date and time to automatic and try again."
        ConnectionProblem.Unexpected -> "The bucket answered with an error. Export the log for details."
    }

@Composable
private fun Field(label: String, value: String, type: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) =
    OutlinedTextField(
        value,
        onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = type),
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
    )

@Composable
private fun FolderStep(vm: AppViewModel, onNext: () -> Unit) {
    val form by vm.form.collectAsState()
    val folders by vm.folders.collectAsState()
    val browsing by vm.browsing.collectAsState()
    var naming by remember { mutableStateOf(false) }
    val chosen = form.prefix
    Column(Modifier.fillMaxSize()) {
        Heading(
            "Where should photos go?",
            "Your camera folder is copied into this folder of the bucket. If you backed up before, pick that folder.",
        )
        Text(
            if (browsing.isEmpty()) "Folders in ${form.bucket}" else browsing,
            Modifier.padding(horizontal = 20.dp, vertical = 6.dp),
            color = Muted,
            fontSize = 14.sp,
        )
        LazyColumn(
            Modifier
                .padding(horizontal = 20.dp)
                .weight(1f, fill = false)
                .clip(RoundedCornerShape(14.dp))
                .border(1.dp, Line, RoundedCornerShape(14.dp)),
        ) {
            if (browsing.isNotEmpty()) {
                item {
                    FolderRow("‹ Up", selected = false, onSelect = {
                        vm.browse(
                            browsing.dropLast(1).substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" },
                        )
                    })
                }
            }
            items(folders) { folder ->
                FolderRow(
                    folder.removePrefix(browsing),
                    selected = folder == chosen,
                    onSelect = { vm.form.value = form.copy(prefix = folder) },
                    onOpen = { vm.browse(folder) },
                )
            }
            if (chosen.isNotEmpty() && chosen !in folders && chosen.startsWith(browsing)) {
                item { FolderRow(chosen.removePrefix(browsing) + " (new)", selected = true, onSelect = {}) }
            }
            item {
                Row(
                    Modifier.fillMaxWidth().clickable { naming = true }.padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(Icons.Plus, null, Modifier.size(20.dp), tint = AccentInk)
                    Text("New folder…", Modifier.padding(start = 14.dp), color = AccentInk, fontSize = 16.sp)
                }
            }
        }
        Column(
            Modifier
                .padding(20.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Page)
                .padding(14.dp),
        ) {
            Text("A photo will be stored as", color = Muted, fontSize = 13.sp)
            Text(
                (chosen.ifEmpty { "(choose a folder)/" }) + EXAMPLE_NAME,
                fontFamily = FontFamily.Monospace,
                fontSize = 14.sp,
            )
        }
        Box(Modifier.weight(0.01f))
        BottomButtons { Primary("Continue", enabled = chosen.isNotEmpty()) { onNext() } }
    }
    if (naming) {
        NewFolderDialog(
            parent = browsing,
            onDone = { prefix ->
                naming = false
                prefix?.let { vm.form.value = form.copy(prefix = it) }
            },
        )
    }
}

@Composable
private fun FolderRow(name: String, selected: Boolean, onSelect: () -> Unit, onOpen: (() -> Unit)? = null) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(if (selected) AccentSoft else Color.White)
            .clickable(onClick = onSelect)
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp)
            .height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Folder, null, Modifier.size(20.dp), tint = if (selected) AccentInk else Muted)
        Text(
            name,
            Modifier.padding(start = 14.dp).weight(1f),
            color = if (selected) AccentInk else Color.Unspecified,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.Medium else FontWeight.Normal,
            maxLines = 1,
        )
        if (selected) Icon(Icons.Check, null, Modifier.size(20.dp), tint = AccentInk)
        if (onOpen != null) {
            IconButton(onClick = onOpen) { Icon(Icons.Chevron, "Open", Modifier.size(18.dp), tint = Muted) }
        }
    }
    HorizontalDivider(color = Line)
}

@Composable
private fun NewFolderDialog(parent: String, onDone: (String?) -> Unit) {
    var text by remember { mutableStateOf("") }
    val check = checkFolder(parent + text)
    AlertDialog(
        onDismissRequest = { onDone(null) },
        title = { Text("New folder") },
        text = {
            Column {
                OutlinedTextField(text, { text = it }, label = { Text("Name, e.g. pixel11/camera") }, singleLine = true)
                if (check is FolderCheck.Invalid && text.isNotBlank()) Text(check.reason, color = Bad, fontSize = 13.sp)
                if (check is FolderCheck.Folder) Text("In the bucket: ${check.prefix}", color = Muted, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onDone((check as FolderCheck.Folder).prefix) },
                enabled = check is FolderCheck.Folder && text.isNotBlank(),
            ) { Text("Use folder") }
        },
        dismissButton = { TextButton(onClick = { onDone(null) }) { Text("Cancel") } },
    )
}

@Composable
private fun PermissionStep(vm: AppViewModel, onNext: () -> Unit) {
    val p by vm.permissions.collectAsState()
    val context = LocalContext.current
    val request =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { vm.refreshDevice() }
    var askedMedia by rememberSaveable { mutableStateOf(false) }
    val appSettings = {
        context.startActivity(
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri()),
        )
    }
    LaunchedEffect(Unit) { vm.refreshDevice() }
    Column(Modifier.fillMaxSize()) {
        Heading("Let it run reliably", "Each of these keeps backups complete and running without you opening the app.")
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            PermissionRow(
                "All photos and videos",
                "Choose \"Allow all\". With selected photos only, the rest would be missed.",
                p.media,
                if (askedMedia) "Settings" else "Allow",
            ) {
                if (askedMedia) {
                    appSettings()
                } else {
                    askedMedia = true
                    request.launch(
                        arrayOf(
                            Manifest.permission.READ_MEDIA_IMAGES,
                            Manifest.permission.READ_MEDIA_VIDEO,
                            Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                        ),
                    )
                }
            }
            PermissionRow(
                "Location in photos",
                "Without it Android removes the location before the app can read a photo.",
                p.location,
                "Allow",
            ) { request.launch(arrayOf(Manifest.permission.ACCESS_MEDIA_LOCATION)) }
            PermissionRow(
                "Notifications",
                "Only when something needs you, and while uploading.",
                p.notifications,
                "Allow",
            ) { request.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
            PermissionRow(
                "Battery: Unrestricted",
                "Otherwise Android may stop long uploads.",
                p.battery,
                "Open",
                appSettings,
            )
        }
        if (!(p.media && p.location)) {
            Text(
                "All photos and location are required before anything is uploaded.",
                Modifier.fillMaxWidth().padding(horizontal = 20.dp),
                color = Muted,
                fontSize = 14.sp,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            )
        }
        BottomButtons { Primary("Continue", enabled = p.media && p.location) { onNext() } }
    }
}

@Composable
private fun PermissionRow(title: String, text: String, done: Boolean, action: String, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(text, color = Muted, fontSize = 14.sp)
        }
        if (done) {
            Icon(Icons.Check, null, Modifier.size(18.dp), tint = Good)
            Text("Done", Modifier.padding(start = 4.dp), color = Good, fontSize = 15.sp)
        } else {
            Button(onClick = onAction, shape = CircleShape) { Text(action) }
        }
    }
    HorizontalDivider(color = Line)
}

@Composable
private fun CheckStep(vm: AppViewModel, onStart: () -> Unit, onOtherFolder: () -> Unit) {
    val form by vm.form.collectAsState()
    val comparison by vm.comparison.collectAsState()
    val busy by vm.busy.collectAsState()
    LaunchedEffect(form.prefix) { if (vm.comparison.value == null) vm.compare() }
    val archive = form.prefix.trimEnd('/') + ".overwritten/"
    Column(Modifier.fillMaxSize()) {
        val c = comparison
        Heading(
            "Check before starting",
            if (c == null) {
                "Comparing the photos and videos on this phone with ${form.prefix}. Nothing is uploaded."
            } else {
                "Compared ${count(c.total.files)} photos and videos on this phone with ${form.prefix}. " +
                    "Nothing has been uploaded yet."
            },
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)) {
            if (c == null) {
                Text(busy ?: "", color = Muted)
            } else {
                CountRow("Already in the bucket", "Same size, kept as they are", count(c.already.files), Good)
                CountRow(
                    "To upload",
                    "Not in the bucket yet · ${bytes(c.toUpload.bytes)}",
                    count(c.toUpload.files),
                    Color.Black,
                )
                CountRow(
                    "Different in the bucket",
                    "Edited on the phone; the old version is kept in $archive",
                    count(c.different.files),
                    Warn,
                )
                Box(Modifier.height(16.dp))
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Page)
                        .padding(14.dp),
                ) {
                    Text(
                        "Expected most of your photos to be there already? " +
                            "A low \"already in the bucket\" number usually means the wrong folder.",
                        fontSize = 14.sp,
                    )
                }
            }
        }
        BottomButtons {
            Primary("Start backup", enabled = c != null && busy == null) {
                vm.startBackup()
                onStart()
            }
        }
        TextButton(
            onClick = onOtherFolder,
            Modifier.fillMaxWidth().padding(bottom = 12.dp),
        ) { Text("Choose another folder") }
    }
}

@Composable
private fun CountRow(title: String, text: String, value: String, color: Color) {
    Row(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium)
            Text(text, color = Muted, fontSize = 14.sp)
        }
        Text(value, color = color, fontSize = 24.sp, fontWeight = FontWeight.Medium)
    }
    HorizontalDivider(color = Line)
}
