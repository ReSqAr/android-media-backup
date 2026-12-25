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
 *                    Blocked           nothing; the attention state asks the user
 *   ScanWorker     new-photo trigger → core.scan (no network) → enqueue drain → re-arm trigger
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mediabackup.app.data.TARGET_ID
import mediabackup.app.graph
import mediabackup.core.DrainResult
import mediabackup.core.EventSink
import mediabackup.core.FileState
import mediabackup.core.Level
import mediabackup.core.Mode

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
                if (kind == "upload") {
                    graph.progress.clear()
                    updateProgress()
                }
            }
        val version = applicationContext.packageManager.getPackageInfo(applicationContext.packageName, 0).versionName
        graph.events.emit(
            Level.Info,
            "drain",
            "started ($mode, app $version, thermal status ${graph.conditions.thermalStatus()})",
        )
        try {
            val result =
                withContext(Dispatchers.IO) {
                    graph.drainer(config, events).drain(config.target, mode, graph.conditions) { stopReasonText() }
                }
            followUp(result, mode)
        } catch (e: CancellationException) {
            throw e // the system stopped the worker; WorkManager reschedules it
        } catch (e: Exception) {
            // Outside the core's classification (e.g. the Keystore): log, retry later, let the watchdog see it.
            graph.events.emit(Level.Error, "drain", "${e.javaClass.simpleName}: ${e.message}")
            graph.scheduler.followUp(UNEXPECTED_RETRY_MS)
        }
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

                    // The constraints usually hold this back; the delay only guards against
                    // WorkManager and DeviceConditions disagreeing about a gate (no hot loop).
                    mode == Mode.Background -> graph.scheduler.followUp(GATE_RECHECK_MS)

                    else -> Unit
                }
            }
        }
    }

    private fun updateProgress() {
        val tallies =
            graph.db
                .dao()
                .tallies(TARGET_ID)
                .associate { it.state to it.files }
        val left = (tallies[FileState.Pending.name] ?: 0) + (tallies[FileState.Dirty.name] ?: 0)
        Notifications.notifyProgress(applicationContext, "Backing up · $left left")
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
    }
}

class ScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val graph = applicationContext.graph
        val config = graph.config.current()
        if (config != null && !config.paused) {
            withContext(Dispatchers.IO) { graph.drainer(config).scan(config.target) }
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
