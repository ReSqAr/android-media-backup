package mediabackup.app.ui

import mediabackup.core.Attention
import java.text.DateFormat
import java.util.Date
import java.util.Locale

fun Attention.describe(): String =
    when (this) {
        Attention.Credentials -> "The bucket rejected the access key, or it no longer exists."
        is Attention.PermissionMissing -> "Allow ${which.joinToString()} so photos are uploaded complete."
        is Attention.ClockSkew -> "The phone's clock is off by $seconds s. Check date and time settings."
        Attention.BatteryRestricted -> "Battery usage is restricted. Set it to \"Unrestricted\" so backups can run."
        Attention.ForegroundDenied -> "Android refused to run the backup in the foreground; it continues slowly."
        Attention.DailyFgsLimit -> "Android's daily background-transfer limit was reached; open the app to continue."
        is Attention.BreakerOpen -> "Too many failures in a row. Retrying at ${time(untilMs)}."
        is Attention.GateBlocking -> reason.replaceFirstChar { it.uppercase() } + "."
        Attention.Paused -> "Backup is paused."
        is Attention.FailedFiles -> "$count file(s) could not be uploaded."
        is Attention.Stale -> "Nothing has been backed up since ${time(sinceMs)} although files are waiting."
    }

fun time(ms: Long): String =
    if (ms <= 0) "never" else DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(ms))

fun bytes(n: Long): String =
    when {
        n >= 1L shl 30 -> String.format(Locale.ROOT, "%.1f GB", n / (1L shl 30).toDouble())
        n >= 1L shl 20 -> String.format(Locale.ROOT, "%.1f MB", n / (1L shl 20).toDouble())
        else -> String.format(Locale.ROOT, "%.0f KB", n / 1024.0)
    }

/** "14:05" today, "12 Dec" otherwise. */
fun clock(ms: Long): String {
    val then =
        java.time.Instant
            .ofEpochMilli(ms)
            .atZone(java.time.ZoneId.systemDefault())
    val today = java.time.LocalDate.now(then.zone)
    val pattern = if (then.toLocalDate() == today) "HH:mm" else "d MMM"
    return java.time.format.DateTimeFormatter
        .ofPattern(pattern)
        .format(then)
}
