/*
 * Everything that keeps a target from making progress, derived fresh from facts
 * and never stored (design §7.3): "nothing fails silently".
 *
 * ```text
 *   attention(meta, summary, env, now) = [ all that apply, most severe first ]
 *
 *   Credentials > PermissionMissing > ClockSkew > BatteryRestricted > ForegroundDenied
 *   > DailyFgsLimit > BreakerOpen > GateBlocking > Paused > FailedFiles > Stale
 * ```
 *
 * The card shows the first entry, details shows all. The watchdog notifies for
 * entries that are [Attention.notifies]: the ones that will not resolve by
 * themselves (waiting for Wi-Fi, a user's pause or the breaker's 15 min cooldown
 * do not notify; if one of them persists, open work turns [Attention.Stale]).
 */
package mediabackup.core

import kotlin.math.abs

const val MAX_CLOCK_SKEW_SEC = 120L
const val STALE_AFTER_MS = DAY_MS

data class Tally(val files: Int = 0, val bytes: Long = 0)

data class Summary(val byState: Map<FileState, Tally>) {
    operator fun get(state: FileState) = byState[state] ?: Tally()

    val open get() = this[FileState.Pending].files + this[FileState.Dirty].files + this[FileState.Uploading].files

    companion object {
        fun of(records: Iterable<FileRecord>) =
            Summary(
                records
                    .groupBy { it.state }
                    .mapValues { (_, files) -> Tally(files.size, files.sumOf { it.size }) },
            )
    }
}

/** What the Android shell knows that the core cannot. */
data class EnvironmentFacts(
    val mediaPermission: Boolean,
    val locationPermission: Boolean,
    val notificationPermission: Boolean,
    val batteryUnrestricted: Boolean,
    val foregroundDenied: Boolean,
    val dailyFgsLimitHit: Boolean,
    val blockingGate: String?,
    val paused: Boolean,
    val setupAtMs: Long,
)

sealed interface Attention {
    val notifies: Boolean get() = true

    data object Credentials : Attention

    data class PermissionMissing(val which: List<String>) : Attention

    data class ClockSkew(val seconds: Long) : Attention

    data object BatteryRestricted : Attention

    data object ForegroundDenied : Attention

    data object DailyFgsLimit : Attention

    /** Resolves itself after the cooldown; if it keeps coming back, [Stale] notifies. */
    data class BreakerOpen(val untilMs: Long) : Attention {
        override val notifies get() = false
    }

    data class GateBlocking(val reason: String) : Attention {
        override val notifies get() = false
    }

    data object Paused : Attention {
        override val notifies get() = false
    }

    data class FailedFiles(val count: Int) : Attention

    data class Stale(val sinceMs: Long) : Attention
}

fun attention(meta: TargetMeta, summary: Summary, env: EnvironmentFacts, nowMs: Long): List<Attention> {
    val missing =
        listOfNotNull(
            "full access to photos and videos".takeUnless { env.mediaPermission },
            "photo location".takeUnless { env.locationPermission && !meta.locationAccessDenied },
            "notifications".takeUnless { env.notificationPermission },
        )
    val lastProgress = maxOf(meta.lastDrainSuccessMs, env.setupAtMs)
    return listOfNotNull(
        Attention.Credentials.takeIf { meta.authFailed },
        Attention.PermissionMissing(missing).takeIf { missing.isNotEmpty() },
        Attention.ClockSkew(meta.clockSkewSec).takeIf { abs(meta.clockSkewSec) > MAX_CLOCK_SKEW_SEC },
        Attention.BatteryRestricted.takeUnless { env.batteryUnrestricted },
        Attention.ForegroundDenied.takeIf { env.foregroundDenied },
        Attention.DailyFgsLimit.takeIf { env.dailyFgsLimitHit },
        Attention.BreakerOpen(meta.breakerOpenUntilMs).takeIf { meta.breakerOpenUntilMs > nowMs },
        env.blockingGate?.let { Attention.GateBlocking(it) },
        Attention.Paused.takeIf { env.paused },
        Attention.FailedFiles(summary[FileState.Failed].files).takeIf { summary[FileState.Failed].files > 0 },
        Attention.Stale(lastProgress).takeIf { summary.open > 0 && nowMs - lastProgress > STALE_AFTER_MS },
    )
}
