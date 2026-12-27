/*
 * The three workers (design §8.1). Each one is a thin shell: read the config,
 * call the core, turn the core's answer into the next scheduling step.
 *
 * ```text
 *   DrainWorker    setForeground(dataSync) → core.drain → follow-up by result:
 *                    Drained           nothing
 *                    RetryAt(t)        drain again at t
 *                    Stopped(gate)     drain again once the gates allow (constraints)
 *                    Stopped(breaker)  drain again after the cooldown
 *                    Stopped(bucket unreachable)  drain again in a minute, also after "Back up now"
 *                    Blocked           nothing; the attention state asks the user
 *   ScanWorker     new-photo trigger → core.scan (no network; skipped while a drain runs, which
 *                  rescans itself) → enqueue drain → re-arm trigger
 *   PeriodicWorker every 6 h → enqueue drain, re-arm trigger, run the watchdog
 * ```
 *
 * An exception the core did not classify is logged and retried in 15 min; it
 * never ends as a silent WorkManager failure.
 *
 * A foreground start that Android refuses, or the daily `dataSync` limit, does
 * not stop the drain: it continues as a plain worker and the shell records the
 * fact for the attention states (degraded, never silent).
 */
package mediabackup.app.work

import android.content.Context
import android.content.pm.ServiceInfo
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mediabackup.app.data.TARGET_ID
import mediabackup.app.graph
import mediabackup.app.ui.count
import mediabackup.app.ui.duration
import mediabackup.app.ui.progressOf
import mediabackup.core.DrainResult
import mediabackup.core.EventSink
import mediabackup.core.FileState
import mediabackup.core.Level
import mediabackup.core.Mode
import mediabackup.core.eta

class DrainWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val graph = context.graph

    override suspend fun doWork(): Result {
        val config = graph.config.current() ?: return Result.success()
        if (config.paused) return Result.success()
        val mode = Mode.valueOf(inputData.getString(MODE) ?: Mode.Background.name)
        startForeground()
        val events =
            EventSink { level, kind, message ->
                graph.events.emit(level, kind, message)
            }
        val version = applicationContext.packageManager.getPackageInfo(applicationContext.packageName, 0).versionName
        graph.events.emit(
            Level.Info,
            "drain",
            "started ($mode, app $version, thermal status ${graph.conditions.thermalStatus()})",
        )
        val notifier =
            CoroutineScope(Dispatchers.IO).launch {
                while (isActive) {
                    delay(NOTIFICATION_EVERY_MS)
                    updateProgress()
                }
            }
        try {
            val result =
                withContext(Dispatchers.IO) {
                    // A drain this one replaced may still be finishing its request: wait for it.
                    val result =
                        graph.runs.waitUnless({ isStopped }) {
                            graph
                                .drainer(
                                    config,
                                    events,
                                ).drain(config.target, mode, graph.conditions) { stopReasonText() }
                        } ?: DrainResult.Stopped("stopped by the system while waiting for the previous run")
                    // Logged in here: a stopped worker never gets past the end of this block.
                    endOfRun(result)?.let { graph.events.emit(Level.Info, "drain", it) }
                    result
                }
            followUp(result, mode)
        } catch (e: CancellationException) {
            notifier.cancel()
            // Nothing is being sent any more; the home screen reads this as "backing up".
            graph.progress.clear()
            throw e // the system stopped the worker; WorkManager reschedules it
        } catch (e: Exception) {
            // Outside the core's classification (e.g. the Keystore): log, retry later, let the watchdog see it.
            graph.events.emit(Level.Error, "drain", "${e.javaClass.simpleName}: ${e.message}")
            graph.scheduler.followUp(UNEXPECTED_RETRY_MS)
        }
        // Joined, so no late update re-posts the notification after the work ends.
        notifier.cancelAndJoin()
        graph.progress.clear()
        withContext(Dispatchers.IO) { Watchdog.check(applicationContext) }
        return Result.success()
    }

    private suspend fun startForeground() {
        try {
            setForeground(foregroundInfo("Checking for new photos…"))
            graph.status.foregroundDenied = false
            graph.status.dailyFgsLimitHit = false
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException: run on as a plain worker, but say so.
            graph.status.foregroundDenied = true
            graph.events.emit(Level.Warn, "foreground", "foreground start refused: ${e.message}")
        }
    }

    private fun stopReasonText(): String? {
        if (!isStopped) return null
        if (stopReason == WorkInfo.STOP_REASON_FOREGROUND_SERVICE_TIMEOUT) graph.status.dailyFgsLimitHit = true
        return "stopped by the system (reason $stopReason)"
    }

    /** The log line for a run that ends with files left; the core logs the other endings itself. */
    private fun endOfRun(result: DrainResult): String? =
        when (result) {
            is DrainResult.Stopped -> "ended early: ${result.reason}"
            is DrainResult.RetryAt -> "ended, the remaining files are retried later"
            DrainResult.Drained, is DrainResult.Blocked -> null
        }

    private fun followUp(result: DrainResult, mode: Mode) {
        val now = System.currentTimeMillis()
        when (result) {
            DrainResult.Drained -> {
                Unit
            }

            is DrainResult.RetryAt -> {
                graph.scheduler.followUp(maxOf(0, result.atMs - now))
            }

            is DrainResult.Blocked -> {
                Unit
            }

            is DrainResult.Stopped -> {
                val breakerUntil = graph.state.meta(TARGET_ID).breakerOpenUntilMs
                when {
                    isStopped -> Unit

                    breakerUntil > now -> graph.scheduler.followUp(breakerUntil - now)

                    // A gate, or the bucket did not answer ("Back up now" has no gates, so only that).
                    // The constraints usually hold a gated drain back; the delay guards against
                    // WorkManager and DeviceConditions disagreeing about a gate (no hot loop).
                    else -> graph.scheduler.followUp(GATE_RECHECK_MS)
                }
            }
        }
    }

    /** "6,830 left · about 4 h 40 min" over "PXL_….mp4 · 312 of 480 MB". */
    private fun updateProgress() {
        val open =
            graph.db
                .dao()
                .tallies(TARGET_ID)
                .filter { it.state in OPEN_STATES }
        val left = open.sumOf { it.files }
        val eta = eta(open.sumOf { it.bytes }, graph.state.meta(TARGET_ID).uploadBytesPerSec)
        val title = "${count(left)} left" + (eta?.let { " · about ${duration(it)}" } ?: "")
        val text =
            graph.progress.current.value?.let {
                "${it.relPath.substringAfterLast(
                    '/',
                )} · ${progressOf(it.sent, it.total)}"
            }
                ?: "Backing up"
        Notifications.notifyProgress(applicationContext, text, title)
    }

    private fun foregroundInfo(text: String) =
        ForegroundInfo(
            Notifications.PROGRESS_ID,
            Notifications.progress(applicationContext, text),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
        )

    companion object {
        const val MODE = "mode"
        private const val GATE_RECHECK_MS = 60_000L
        private const val UNEXPECTED_RETRY_MS = 15 * 60_000L
        private const val NOTIFICATION_EVERY_MS = 2_000L
        private val OPEN_STATES = setOf(FileState.Pending.name, FileState.Dirty.name, FileState.Uploading.name)
    }
}

class ScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        val config = graph.config.current()
        if (config != null && !config.paused) {
            withContext(Dispatchers.IO) { graph.runs.ifFree { graph.drainer(config).scan(config.target) } }
            graph.scheduler.drain(Mode.Background)
        }
        graph.scheduler.armContentTrigger(ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }
}

class PeriodicWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        val config = graph.config.current() ?: return Result.success()
        if (!config.paused) {
            graph.scheduler.drain(Mode.Background)
            graph.scheduler.armContentTrigger()
        }
        withContext(Dispatchers.IO) { Watchdog.check(applicationContext) }
        return Result.success()
    }
}
