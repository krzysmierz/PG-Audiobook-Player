package pg.audiobook.probe

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.SystemClock

private const val SERVICE_CHANNEL = "service"
private const val TAP_CHANNEL = "tap"
private const val TAP = "tap"
private const val HOST = "host"
private const val POSTED = "posted"

class ProbeService : Service() {
    private var keepsLink = false

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = Notification.Builder(this, SERVICE_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(getString(R.string.service_title))
            .setOngoing(true)
            .build()
        startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        if (intent?.action == TAP) {
            val waited = SystemClock.elapsedRealtime() - intent.getLongExtra(POSTED, 0)
            ProbeLog.add(this, "Dotknięto powiadomienia po $waited ms")
            playSilence(this, { ProbeLog.add(this, "Dotknięcie: $it") }, { if (!keepsLink) stopSelf() })
        } else {
            intent?.getStringExtra(HOST)?.let {
                keepsLink = true
                ProbeLink.start(this, it)
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ProbeLog.add(this, "Usługa zakończona")
        super.onDestroy()
    }

    companion object {
        /** Both channels are silent, because a notification sound takes audio focus from playback for about 2 s. */
        fun createChannels(context: Context) = context.getSystemService(NotificationManager::class.java)
            .createNotificationChannels(
                listOf(
                    NotificationChannel(SERVICE_CHANNEL, "Połączenie", NotificationManager.IMPORTANCE_LOW),
                    NotificationChannel(TAP_CHANNEL, "Przejęcie", NotificationManager.IMPORTANCE_HIGH)
                        .apply { setSound(null, null) },
                ),
            )

        fun holdLink(context: Context, host: String) {
            context.startForegroundService(Intent(context, ProbeService::class.java).putExtra(HOST, host))
        }

        fun offerTap(context: Context, id: String) {
            val intent = Intent(context, ProbeService::class.java).setAction(TAP)
                .putExtra(POSTED, SystemClock.elapsedRealtime())
            val tap = PendingIntent.getForegroundService(
                context, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val notification = Notification.Builder(context, TAP_CHANNEL)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(context.getString(R.string.tap_title))
                .setContentText("${context.getString(R.string.tap_text)} · ${BuildConfig.FLAVOR} $id")
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(tap)
                .setAutoCancel(true)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(2, notification)
        }
    }
}
