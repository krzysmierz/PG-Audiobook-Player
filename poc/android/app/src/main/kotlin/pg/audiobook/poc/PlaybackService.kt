package pg.audiobook.poc

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Bundle
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

@OptIn(UnstableApi::class)
fun mediaSourceFactory(context: Context) = DefaultMediaSourceFactory(context, BookExtractorsFactory(context))

private const val STORAGE_PROBLEM = "storageProblem"

private fun StorageProblem?.toExtras() = Bundle().apply { putString(STORAGE_PROBLEM, this@toExtras?.name) }

val MediaController.storageProblem: StorageProblem?
    get() = sessionExtras.getString(STORAGE_PROBLEM)?.let(StorageProblem::valueOf)

@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private lateinit var player: BookPlayer
    private lateinit var session: MediaSession
    private val scope = MainScope()
    private var macNotification: Notification? = null

    override fun onCreate() {
        super.onCreate()
        val speech = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
        val exo = ExoPlayer.Builder(this, mediaSourceFactory(this))
            .setAudioAttributes(speech, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .setSeekBackIncrementMs(15_000)
            .setSeekForwardIncrementMs(15_000)
            .build()
        player = BookPlayer(exo, StateStore(filesDir.resolve("state.json")), CopyReader(this), PhoneDevice(this))
        val model = MacModel.get(this)
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = model.listeningChanged()
        })
        running.value = player
        session = MediaSession.Builder(this, player)
            .setSessionActivity(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .setCallback(ResolveUris)
            .setSessionExtras(player.storageProblem.toExtras())
            .build()
        player.onStorageProblemChanged = { session.setSessionExtras(player.storageProblem.toExtras()) }
        scope.launch {
            model.state.map { state -> state.sync.mac?.playing.takeIf { state.isMacSession } to state.isMacSession }
                .distinctUntilChanged().drop(1).collect { (plays, isMacSession) -> showMacSession(plays == true, isMacSession) }
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == TAKE_OVER) MacModel.get(this).takeOver()
        return super.onStartCommand(intent, flags, startId)
    }

    // The phone stays reachable while the Mac plays (D-11)

    internal fun showMacSession(plays: Boolean, isMacSession: Boolean) {
        macNotification = if (isMacSession) MacSessionNotification.build(this, plays) else null
        try {
            // A service that is only bound would end together with the app's screen.
            if (isMacSession) startForegroundService(Intent(this, PlaybackService::class.java))
            triggerNotificationUpdate()
        } catch (e: ForegroundServiceStartNotAllowedException) {
            Log.w("PlaybackService", "The Mac cannot reach this phone in the background", e)
            macNotification = null
        }
    }

    /**
     * Not `onUpdateNotification`: once its default has run, Media3 follows every later call with its own notification
     * and leaves the foreground 10 min after the pause.
     */
    override fun onUpdateNotificationAsync(session: MediaSession, startInForegroundRequired: Boolean): ListenableFuture<Void?> {
        val notification = macNotification ?: return super.onUpdateNotificationAsync(session, startInForegroundRequired)
        // The same ID, so it replaces the player's notification and keeps the service in the foreground.
        startForeground(
            DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
        )
        return Futures.immediateVoidFuture()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        if (macNotification == null) super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        scope.cancel()
        running.value = null
        player.save()
        session.release()
        player.release()
        super.onDestroy()
    }

    companion object {
        const val TAKE_OVER = "pg.audiobook.poc.TAKE_OVER"
        private val running = MutableStateFlow<BookPlayer?>(null)

        /** For synchronization in the same process. The UI controls playback through the media session. */
        val player: StateFlow<BookPlayer?> = running
    }

    /** MediaController drops playable URIs, so they travel in the request metadata. */
    private object ResolveUris : MediaSession.Callback {
        override fun onAddMediaItems(
            mediaSession: MediaSession,
            controller: MediaSession.ControllerInfo,
            mediaItems: List<MediaItem>,
        ): ListenableFuture<List<MediaItem>> =
            Futures.immediateFuture(mediaItems.map { it.buildUpon().setUri(it.requestMetadata.mediaUri).build() })
    }
}
