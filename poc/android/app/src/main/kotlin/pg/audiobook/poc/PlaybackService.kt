package pg.audiobook.poc

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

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
        player = BookPlayer(exo, StateStore(filesDir.resolve("state.json")), CopyReader(this))
        running.value = player
        session = MediaSession.Builder(this, player)
            .setSessionActivity(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .setCallback(ResolveUris)
            .setSessionExtras(player.storageProblem.toExtras())
            .build()
        player.onStorageProblemChanged = { session.setSessionExtras(player.storageProblem.toExtras()) }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        running.value = null
        player.save()
        session.release()
        player.release()
        super.onDestroy()
    }

    companion object {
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
