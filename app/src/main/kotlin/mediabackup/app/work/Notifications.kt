package mediabackup.app.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import mediabackup.app.ui.MainActivity

object Notifications {
    const val PROGRESS_ID = 1
    private const val ATTENTION_ID = 2
    private const val PROGRESS = "progress"
    private const val ATTENTION = "attention"

    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(PROGRESS, "Backup progress", NotificationManager.IMPORTANCE_LOW),
        )
        manager.createNotificationChannel(
            NotificationChannel(ATTENTION, "Backup needs attention", NotificationManager.IMPORTANCE_DEFAULT),
        )
    }

    fun progress(context: Context, text: String, title: String = "Media backup"): Notification =
        Notification
            .Builder(context, PROGRESS)
            .setSmallIcon(mediabackup.app.R.drawable.ic_stat_backup)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp(context))
            .build()

    fun notifyProgress(context: Context, text: String, title: String = "Media backup") {
        runCatching { manager(context).notify(PROGRESS_ID, progress(context, text, title)) }
    }

    fun notifyAttention(context: Context, text: String) {
        val notification =
            Notification
                .Builder(context, ATTENTION)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Backup needs attention")
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openApp(context))
                .build()
        runCatching { manager(context).notify(ATTENTION_ID, notification) }
    }

    fun cancelAttention(context: Context) = manager(context).cancel(ATTENTION_ID)

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    private fun openApp(context: Context) =
        PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE,
        )
}
