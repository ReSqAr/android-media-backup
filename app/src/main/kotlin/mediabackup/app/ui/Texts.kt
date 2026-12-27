package mediabackup.app.ui

import mediabackup.core.Attention
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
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

private fun local(ms: Long) = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())

fun day(ms: Long): LocalDate = local(ms).toLocalDate()

/** "06:57:56" */
fun timeOfDay(ms: Long): String = DateTimeFormatter.ofPattern("HH:mm:ss").format(local(ms))

/** "Today", "Yesterday", "Friday 25 December". */
fun dayName(day: LocalDate, today: LocalDate = LocalDate.now()): String =
    when (day) {
        today -> "Today"
        today.minusDays(1) -> "Yesterday"
        else -> DateTimeFormatter.ofPattern("EEEE d MMMM").format(day)
    }

/** "Today 06:57", "Yesterday 20:47", "25 Dec 20:47", "Never". */
fun dayAndTime(ms: Long, today: LocalDate = LocalDate.now()): String {
    if (ms <= 0) return "Never"
    val then = local(ms)
    val day = then.toLocalDate()
    val name = if (day >= today.minusDays(1)) dayName(day, today) else DateTimeFormatter.ofPattern("d MMM").format(day)
    return "$name ${DateTimeFormatter.ofPattern("HH:mm").format(then)}"
}
