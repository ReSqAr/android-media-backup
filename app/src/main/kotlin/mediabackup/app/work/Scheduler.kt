/*
 * How work reaches the core (design §8.1). Seeing a photo and uploading it are
 * separate jobs:
 *
 * ```text
 *   new photo ─> ScanWorker (content-URI trigger, no constraints) ─> rows Dirty, card updates
 *                    └─> drain(Background)                      SOON     gates as constraints
 *   every 6 h ─> PeriodicWorker ─> drain(Background) + watchdog  SOON
 *   "Back up now" ─────────────────> drain(BackUpNow)            REPLACE  no constraints
 *   drain ended with RetryAt / breaker ─> drain(Background, delay) APPEND_OR_REPLACE
 *
 *   SOON = KEEP while a drain is running (it rescans before it ends), else REPLACE: a drain
 *          queued for later (a file backing off for hours, the breaker) must not hold back
 *          new photos; the drain that replaces it works out its own follow-up.
 * ```
 *
 * All drains share one unique work name, so they are queued one after another;
 * [RunLock] covers the moment a replaced drain is still finishing. "Back up now"
 * replaces a drain that is waiting for its gates.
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
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import mediabackup.app.data.ConfigStore
import mediabackup.core.Mode
import java.util.concurrent.TimeUnit

class Scheduler(context: Context, private val config: ConfigStore) {
    private val work by lazy { WorkManager.getInstance(context) }

    /** Starts a drain: "Back up now" at once, a background drain as soon as its gates allow (SOON above). */
    fun drain(mode: Mode) {
        if (mode == Mode.BackUpNow) return enqueue(mode, 0, ExistingWorkPolicy.REPLACE)
        val existing = work.getWorkInfosForUniqueWork(DRAIN)
        existing.addListener({
            val running =
                runCatching { existing.get() }.getOrDefault(emptyList()).any {
                    it.state ==
                        WorkInfo.State.RUNNING
                }
            enqueue(mode, 0, if (running) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE)
        }, Runnable::run)
    }

    /** Called by a running drain: another one after it, [delayMs] from now. */
    fun followUp(delayMs: Long) = enqueue(Mode.Background, delayMs, ExistingWorkPolicy.APPEND_OR_REPLACE)

    private fun enqueue(mode: Mode, delayMs: Long, policy: ExistingWorkPolicy) {
        val request =
            OneTimeWorkRequestBuilder<DrainWorker>()
                .setInputData(workDataOf(DrainWorker.MODE to mode.name))
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .apply { if (mode == Mode.Background) setConstraints(gates()) }
                .build()
        work.enqueueUniqueWork(DRAIN, policy, request)
    }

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

    companion object {
        const val DRAIN = "drain"
        const val SCAN_TRIGGER = "scan-trigger"
        const val PERIODIC = "periodic"
    }
}
