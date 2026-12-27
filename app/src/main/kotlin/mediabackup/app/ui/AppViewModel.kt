/*
 * UI state and actions. All numbers come from Room flows over the status table,
 * so the card renders instantly from the last known state (Q3); `busy` marks
 * work in progress ("checking…").
 *
 * Setup ends in a *paused* target plus a preview reconcile (scan + listing, no
 * uploads): the card then shows how many files are already in the bucket under
 * the chosen prefix, which is where a wrong prefix becomes visible (design §8.3).
 */
package mediabackup.app.ui

import android.app.Application
import android.content.Intent
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.work.WorkInfo
import androidx.work.WorkManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mediabackup.app.data.Config
import mediabackup.app.data.ConfigStore
import mediabackup.app.data.EventEntity
import mediabackup.app.data.FileEntity
import mediabackup.app.data.TARGET_ID
import mediabackup.app.data.toCore
import mediabackup.app.graph
import mediabackup.app.work.Scheduler
import mediabackup.app.work.Watchdog
import mediabackup.core.Attention
import mediabackup.core.Comparison
import mediabackup.core.ConnectionResult
import mediabackup.core.FailureKind
import mediabackup.core.FileEvent
import mediabackup.core.FileRecord
import mediabackup.core.FileState
import mediabackup.core.HomeStatus
import mediabackup.core.Mode
import mediabackup.core.Summary
import mediabackup.core.Tally
import mediabackup.core.TargetMeta
import mediabackup.core.checkConnection
import mediabackup.core.homeStatus
import mediabackup.core.next
import mediabackup.core.regionFromEndpoint
import mediabackup.core.retryAll
import java.io.File
import java.time.Instant

data class PermissionState(
    val media: Boolean = false,
    val location: Boolean = false,
    val notifications: Boolean = false,
    val battery: Boolean = false,
)

data class SetupForm(
    val endpoint: String = "https://nbg1.your-objectstorage.com",
    val region: String = "nbg1",
    val bucket: String = "",
    val accessKeyId: String = "",
    val secret: String = "",
    val prefix: String = "",
    val requireCharging: Boolean = false,
)

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val graph = application.graph
    private val dao = graph.db.dao()
    private val refresh = MutableStateFlow(0)

    val busy = MutableStateFlow<String?>(null)
    val message = MutableStateFlow<String?>(null)

    val config: StateFlow<Config?> = graph.config.config

    val summary: StateFlow<Summary> =
        dao
            .talliesFlow(TARGET_ID)
            .map { rows -> Summary(rows.associate { FileState.valueOf(it.state) to Tally(it.files, it.bytes) }) }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, Summary(emptyMap()))

    val meta: StateFlow<TargetMeta> =
        dao
            .metaFlow(TARGET_ID)
            .map { it?.toCore() ?: TargetMeta(TARGET_ID) }
            .stateIn(viewModelScope, SharingStarted.Eagerly, TargetMeta(TARGET_ID))

    val attention: StateFlow<List<Attention>> =
        combine(config, summary, meta, refresh) { config, _, _, _ ->
            config?.let { withContext(Dispatchers.IO) { Watchdog.attentionFor(getApplication(), it) } }.orEmpty()
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val files: StateFlow<List<FileEntity>> =
        dao.attentionFilesFlow(TARGET_ID).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Path and size of the file being uploaded; Room re-emits on every write, this only on a change. */
    val uploadingFile: StateFlow<Pair<String, Long>?> =
        dao
            .attentionFilesFlow(TARGET_ID)
            .map { rows -> rows.firstOrNull { it.state == FileState.Uploading.name }?.let { it.relPath to it.size } }
            .distinctUntilChanged()
            .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Bytes sent of a big file being uploaded (multipart only), updated while it is sent. */
    val fileProgress = graph.progress.current

    private val eventLimit = MutableStateFlow(EVENT_PAGE)

    /** The newest log lines, newest first; [showMoreEvents] adds a page. Read only while the page is open. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val events: StateFlow<List<EventEntity>> =
        eventLimit
            .flatMapLatest { dao.recentEventsFlow(it) }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())

    /** Called when the end of a list of [shown] lines is reached. */
    fun showMoreEvents(shown: Int) {
        if (shown >= eventLimit.value) eventLimit.value = shown + EVENT_PAGE
    }

    /** What the most recent run that uploaded anything has uploaded. */
    val lastUpload: StateFlow<Tally> =
        dao
            .lastRunUploadsFlow()
            .map(::uploadTally)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(), Tally(0, 0))

    /** A drain is running: WorkManager says so, or a file is being sent right now (seen sooner). */
    val draining: StateFlow<Boolean> =
        combine(
            WorkManager
                .getInstance(application)
                .getWorkInfosForUniqueWorkFlow(Scheduler.DRAIN)
                .map { infos -> infos.any { it.state == WorkInfo.State.RUNNING } },
            graph.progress.current,
        ) { running, sending -> running || sending != null }
            .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The home screen's one status (missing count, complete, waiting, needs you). */
    val home: StateFlow<HomeStatus> =
        combine(summary, attention, meta, draining) { summary, attention, meta, draining ->
            homeStatus(summary, attention, meta, draining)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, HomeStatus.Queued(Tally()))

    /** Failed files for their own page; [failedKinds] feeds the filter chips. */
    val failed: StateFlow<List<FileRecord>> =
        dao
            .failedFlow(TARGET_ID)
            .map { rows -> rows.map { it.toCore() } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val failedKinds: StateFlow<Map<FailureKind, Int>> =
        failed
            .map { files -> files.groupingBy { it.failureKind ?: FailureKind.Unreadable }.eachCount() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    fun retryFailed(kind: FailureKind? = null) =
        work(null) {
            val count = retryAll(graph.state, TARGET_ID, kind)
            if (count > 0) graph.scheduler.drain(Mode.Background)
        }

    // Setup: each step's result is kept here so the screens are plain renderings of it.
    val connection = MutableStateFlow<ConnectionResult?>(null)
    val folders = MutableStateFlow<List<String>>(emptyList())
    val comparison = MutableStateFlow<Comparison?>(null)

    val form = MutableStateFlow(SetupForm())

    /** The folder whose sub-folders [folders] lists ("" = bucket root). */
    val browsing = MutableStateFlow("")

    fun startSetup() {
        form.value = formFromConfig()
        connection.value = null
        comparison.value = null
        browsing.value = ""
    }

    /** Step 1: one listing and the server clock. Region is derived from well-known endpoints. */
    fun connect(onConnected: () -> Unit) =
        work("Connecting…") {
            val result = checkConnection(graph.objectStore(toConfig(form.value, paused = true)), graph.clock)
            connection.value = result
            if (result is ConnectionResult.Connected) {
                folders.value = result.folders
                browsing.value = ""
                withContext(Dispatchers.Main) { onConnected() }
            }
        }

    /** Step 2: browse into a folder of the bucket. */
    fun browse(parent: String) =
        work(null) {
            folders.value = graph.objectStore(toConfig(form.value, paused = true)).listFolders(parent)
            browsing.value = parent
        }

    /** Step 4: saves the setup paused and compares; nothing is uploaded until [startBackup]. */
    fun compare() {
        comparison.value = null
        saveSetup(form.value) {}
    }

    fun startBackup() = setPaused(false)

    val permissions = MutableStateFlow(PermissionState())
    val thermalStatus = MutableStateFlow(0)

    fun refreshDevice() {
        val device = graph.conditions
        permissions.value =
            PermissionState(
                media =
                    device.granted(android.Manifest.permission.READ_MEDIA_IMAGES) &&
                        device.granted(android.Manifest.permission.READ_MEDIA_VIDEO),
                location = device.granted(android.Manifest.permission.ACCESS_MEDIA_LOCATION),
                notifications = device.granted(android.Manifest.permission.POST_NOTIFICATIONS),
                battery = device.batteryUnrestricted(),
            )
        thermalStatus.value = device.thermalStatus()
    }

    fun setRequireCharging(on: Boolean) = updateConfig { it.copy(requireCharging = on) }

    fun setPauseWhenWarm(on: Boolean) = updateConfig { it.copy(pauseWhenWarm = on) }

    /** Saves a setting that the queued work's constraints depend on, then re-queues it. */
    private fun updateConfig(change: (Config) -> Config) {
        val current = config.value ?: return
        val updated = change(current)
        graph.config.save(updated)
        if (!updated.paused) {
            graph.scheduler.stopDrains()
            graph.scheduler.start()
        }
        refresh.value++
    }

    fun isWarmPauseActive() = config.value?.pauseWhenWarm != false && graph.conditions.isWarm()

    fun onResume() {
        refreshDevice()
        refresh.value++
        if (config.value?.paused == false) {
            graph.scheduler.armContentTrigger()
            graph.scheduler.schedulePeriodic()
        }
        viewModelScope.launch(Dispatchers.IO) { Watchdog.check(getApplication()) }
    }

    fun formFromConfig(): SetupForm =
        config.value?.let {
            SetupForm(it.endpoint, it.region, it.bucket, it.accessKeyId, "", it.prefix, it.requireCharging)
        } ?: SetupForm()

    /** Saves the setup paused and runs the preview reconcile. A changed prefix forgets all cached state. */
    fun saveSetup(form: SetupForm, onDone: () -> Unit) =
        work("Comparing your photos with the bucket…") {
            val old = config.value
            val new = toConfig(form, paused = true)
            graph.scheduler.stopDrains()
            // Waits for a stopped drain to finish its request, so it cannot write into the reset tables.
            graph.runs.wait {
                if (old == null || old.prefix != new.prefix || old.bucket != new.bucket ||
                    old.endpoint != new.endpoint
                ) {
                    graph.state.reset(TARGET_ID)
                }
                graph.config.save(new)
                val drainer = graph.drainer(new)
                drainer.scan(new.target)
                drainer.reconcileByListing(new.target)
            }
            comparison.value = Comparison.of(graph.state.files(TARGET_ID))
            withContext(Dispatchers.Main) { onDone() }
        }

    /**
     * Removes this backup from the phone: stops all work, aborts our own unfinished multipart
     * uploads (best effort), forgets status, log and configuration. Never deletes an object.
     */
    fun removeBackup() =
        work("Removing backup…") {
            graph.scheduler.stopAll()
            graph.runs.wait {
                config.value?.let { current ->
                    val store = graph.objectStore(current)
                    graph.state.sessions(TARGET_ID).forEach { runCatching { store.abort(it.key, it.uploadId) } }
                }
                graph.state.reset(TARGET_ID)
            }
            dao.deleteAllEvents()
            graph.status.notified = emptySet()
            graph.config.clear()
        }

    fun setPaused(paused: Boolean) {
        val current = config.value ?: return
        graph.config.save(current.copy(paused = paused))
        if (paused) graph.scheduler.stopDrains() else graph.scheduler.start()
    }

    fun backUpNow() {
        if (config.value?.paused == true) setPaused(false)
        graph.scheduler.drain(Mode.BackUpNow)
    }

    fun isMetered() = graph.conditions.isMetered()

    fun verify() =
        work("Verifying against the bucket…") {
            graph.state.putMeta(graph.state.meta(TARGET_ID).copy(lastFullReconcileMs = 0))
            graph.scheduler.drain(Mode.BackUpNow)
        }

    fun retry(file: FileRecord) =
        work(null) {
            graph.state.put(next(file, FileEvent.ManualRetry))
            graph.scheduler.drain(Mode.Background)
        }

    fun exportLog(onReady: (Intent) -> Unit) =
        work("Exporting log…") {
            val dir = File(getApplication<Application>().cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, "originals-log.txt")
            val app = getApplication<Application>()
            val version = app.packageManager.getPackageInfo(app.packageName, 0).versionName
            file.printWriter().use { out ->
                out.println(
                    "# Originals $version · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MODEL}",
                )
                out.println("# exported ${Instant.now()} · times are UTC")
                dao.allEvents().forEach {
                    out.println(
                        "${Instant.ofEpochMilli(it.ts)} ${it.level} ${it.kind} ${it.message}",
                    )
                }
            }
            val uri =
                FileProvider.getUriForFile(
                    getApplication(),
                    "${getApplication<Application>().packageName}.files",
                    file,
                )
            val share =
                Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            withContext(Dispatchers.Main) { onReady(Intent.createChooser(share, "Export log")) }
        }

    private fun toConfig(form: SetupForm, paused: Boolean): Config {
        val old = config.value
        val secret =
            if (form.secret.isNotEmpty()) graph.secrets.encrypt(form.secret) else old?.secretCiphertext.orEmpty()
        return Config(
            endpoint = form.endpoint.trim(),
            region = form.region.trim().ifEmpty { regionFromEndpoint(form.endpoint) ?: "us-east-1" },
            bucket = form.bucket.trim(),
            accessKeyId = form.accessKeyId.trim(),
            secretCiphertext = secret,
            folder = ConfigStore.DEFAULT_FOLDER,
            prefix = form.prefix,
            requireCharging = form.requireCharging,
            paused = paused,
            setupAtMs = old?.setupAtMs ?: System.currentTimeMillis(),
            pauseWhenWarm = old?.pauseWhenWarm ?: true,
        )
    }

    private fun work(label: String?, block: suspend () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            busy.value = label
            try {
                block()
            } catch (e: Exception) {
                message.value = "${e.javaClass.simpleName}: ${e.message}"
            } finally {
                busy.value = null
                refresh.value++
            }
        }
    }
}

private const val EVENT_PAGE = 300
