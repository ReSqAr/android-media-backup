/*
 * How work reaches the core (design §8.1). Seeing a photo and uploading it are
 * separate jobs:
 *
 * ```text
 *   new photo ─> ScanWorker (content-URI trigger, no constraints) ─> rows Dirty, card updates
 *                    └─> drain(Background)                      KEEP     gates as constraints
 *   every 6 h ─> PeriodicWorker ─> drain(Background) + watchdog  KEEP
 *   "Back up now" ─────────────────> drain(BackUpNow)            REPLACE  no constraints
 *   drain ended with RetryAt / breaker ─> drain(Background, delay) APPEND_OR_REPLACE
 * ```
 *
 * All drains share one unique work name, so at most one runs per target: two
 * concurrent drains could upload the same file twice. "Back up now" replaces a
 * drain that is waiting for its gates.
 */
package mediabackup.app.work

import android.content.Context
import android.provider.MediaStore
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import mediabackup.app.data.ConfigStore
import mediabackup.core.Mode
import java.util.concurrent.TimeUnit

class Scheduler(context: Context, private val config: ConfigStore) {
    private val work by lazy { WorkManager.getInstance(context) }

    fun drain(mode: Mode, delayMs: Long = 0, policy: ExistingWorkPolicy = defaultPolicy(mode)) {
        val request =
            OneTimeWorkRequestBuilder<DrainWorker>()
                .setInputData(workDataOf(DrainWorker.MODE to mode.name))
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .apply { if (mode == Mode.Background) setConstraints(gates()) }
                .build()
        work.enqueueUniqueWork(DRAIN, policy, request)
    }

    fun followUp(delayMs: Long) = drain(Mode.Background, delayMs, ExistingWorkPolicy.APPEND_OR_REPLACE)

    /**
     * Arms the new-photo trigger. A content-URI trigger fires once, so ScanWorker re-arms it with
     * APPEND_OR_REPLACE (queued behind itself; REPLACE would cancel the running scan); the app re-arms
     * with KEEP on every start in case it was lost.
     */
    fun armContentTrigger(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        val constraints =
            Constraints
                .Builder()
                .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
                .setTriggerContentUpdateDelay(5, TimeUnit.SECONDS)
                .build()
        val request = OneTimeWorkRequestBuilder<ScanWorker>().setConstraints(constraints).build()
        work.enqueueUniqueWork(SCAN_TRIGGER, policy, request)
    }

    fun schedulePeriodic() {
        val request = PeriodicWorkRequestBuilder<PeriodicWorker>(6, TimeUnit.HOURS).build()
        work.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP, request)
    }

    /** Everything a configured, unpaused target needs. Idempotent. */
    fun start() {
        armContentTrigger()
        schedulePeriodic()
        drain(Mode.Background)
    }

    fun stopDrains() = work.cancelUniqueWork(DRAIN)

    fun stopAll() {
        listOf(DRAIN, SCAN_TRIGGER, PERIODIC).forEach { work.cancelUniqueWork(it) }
    }

    private fun gates(): Constraints =
        Constraints
            .Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresBatteryNotLow(true)
            .setRequiresCharging(config.current()?.requireCharging == true)
            .build()

    private fun defaultPolicy(mode: Mode) =
        if (mode == Mode.BackUpNow) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP

    companion object {
        const val DRAIN = "drain"
        const val SCAN_TRIGGER = "scan-trigger"
        const val PERIODIC = "periodic"
    }
}
