package pg.audiobook.poc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon

/** All channels are silent. The sound of a notification would take audio focus from the book for about 2 s. */
private fun channel(context: Context, id: String, name: Int, importance: Int): String {
    val channel = NotificationChannel(id, context.getString(name), importance).apply { setSound(null, null) }
    context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    return id
}

private fun openApp(context: Context, code: Int, edit: Intent.() -> Unit = {}) = PendingIntent.getActivity(
    context, code, Intent(context, MainActivity::class.java).apply(edit),
    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
)

/** „Gra na Macu · Przejmij”, as long as the phone waits for the end of that session (D-11). */
object MacSessionNotification {
    fun build(context: Context, plays: Boolean): Notification {
        val takeOver = PendingIntent.getService(
            context, 0, Intent(context, PlaybackService::class.java).setAction(PlaybackService.TAKE_OVER), PendingIntent.FLAG_IMMUTABLE,
        )
        val icon = Icon.createWithResource(context, android.R.drawable.ic_media_play)
        val label = context.getString(if (plays) R.string.take_over_short else R.string.continue_here)
        return Notification.Builder(context, channel(context, "mac", R.string.channel_mac, NotificationManager.IMPORTANCE_LOW))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(context.getString(if (plays) R.string.plays_on_mac else R.string.paused_on_mac))
            .setContentIntent(openApp(context, 1))
            .addAction(Notification.Action.Builder(icon, label, takeOver).build())
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .build()
    }
}

/** Android needs a touch before sound may start. The app itself checks the 60 s, because the system allows a much later one. */
object TakeoverNotification {
    const val TRANSFER = "transfer"
    private const val ID = 2

    fun show(context: Context, transfer: String) {
        val notification = Notification.Builder(context, channel(context, "takeover", R.string.channel_takeover, NotificationManager.IMPORTANCE_HIGH))
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(context.getString(R.string.takeover_title))
            .setContentText(context.getString(R.string.takeover_text))
            .setContentIntent(openApp(context, 2) { putExtra(TRANSFER, transfer) })
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setTimeoutAfter(60_000)
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(ID, notification)
    }

    fun hide(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(ID)
}
