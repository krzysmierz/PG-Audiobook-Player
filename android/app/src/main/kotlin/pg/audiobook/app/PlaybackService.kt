package pg.audiobook.app

import android.app.PendingIntent
import android.content.Intent
import android.os.Bundle
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.CommandButton
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.guava.future
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pg.audiobook.domain.PlaybackSettings
import pg.audiobook.media.BookPlayer
import pg.audiobook.media.mediaSourceFactory

/** Keeps the book playing without the screen. The app and the system control the same [BookPlayer]. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    private val scope = MainScope()
    private val opening = Mutex()
    private lateinit var player: BookPlayer
    private lateinit var session: MediaSession

    override fun onCreate() {
        super.onCreate()
        val speech = AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build()
        val exo = ExoPlayer.Builder(this, mediaSourceFactory(this))
            .setAudioAttributes(speech, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
        val model = appModel
        player = BookPlayer(exo, model.store)
        session = MediaSession.Builder(this, player)
            .setSessionActivity(
                PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
            )
            .setCallback(Callback())
            .build()
        setMediaNotificationProvider(DefaultMediaNotificationProvider(this).apply { setSmallIcon(R.drawable.ic_headphones) })
        running.value = player
        scope.launch {
            model.settings.collect {
                player.settings = it
                session.setMediaButtonPreferences(buttons(it))
            }
        }
        scope.launch { openLastBook() }
    }

    /** The start of the service and a play button on headphones can ask for it at the same time. */
    private suspend fun openLastBook() = opening.withLock {
        appModel.awaitReady()
        if (player.state.value.book == null) appModel.local.lastBook?.let { appModel.open(it) }
    }

    /** Skips stand next to the play button, because they are used far more often than chapters. */
    private fun buttons(settings: PlaybackSettings): List<CommandButton> {
        // The lock screen has no secondary places and shows the overflow there.
        fun button(icon: Int, name: Int, slot: Int, vararg values: Any) =
            CommandButton.Builder(icon).setDisplayName(getString(name, *values)).setSlots(slot, CommandButton.SLOT_OVERFLOW)

        val back = settings.skipBackMs / 1000
        val forward = settings.skipForwardMs / 1000
        val backIcon = when (back) {
            5L -> CommandButton.ICON_SKIP_BACK_5
            10L -> CommandButton.ICON_SKIP_BACK_10
            15L -> CommandButton.ICON_SKIP_BACK_15
            30L -> CommandButton.ICON_SKIP_BACK_30
            else -> CommandButton.ICON_SKIP_BACK
        }
        val forwardIcon = when (forward) {
            5L -> CommandButton.ICON_SKIP_FORWARD_5
            10L -> CommandButton.ICON_SKIP_FORWARD_10
            15L -> CommandButton.ICON_SKIP_FORWARD_15
            30L -> CommandButton.ICON_SKIP_FORWARD_30
            else -> CommandButton.ICON_SKIP_FORWARD
        }
        return listOf(
            button(backIcon, R.string.skip_back, CommandButton.SLOT_BACK, back).setPlayerCommand(Player.COMMAND_SEEK_BACK).build(),
            button(forwardIcon, R.string.skip_forward, CommandButton.SLOT_FORWARD, forward).setPlayerCommand(Player.COMMAND_SEEK_FORWARD).build(),
            // As player commands they would lose their place on the lock screen to the skips.
            button(CommandButton.ICON_PREVIOUS, R.string.previous_chapter, CommandButton.SLOT_BACK_SECONDARY).setSessionCommand(previousChapter).build(),
            button(CommandButton.ICON_NEXT, R.string.next_chapter, CommandButton.SLOT_FORWARD_SECONDARY).setSessionCommand(nextChapter).build(),
        )
    }

    private inner class Callback : MediaSession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
            val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS.buildUpon().add(previousChapter).add(nextChapter).build()
            return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(commands).build()
        }

        override fun onCustomCommand(
            session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle,
        ): ListenableFuture<SessionResult> {
            if (customCommand == previousChapter) player.previousChapter() else player.nextChapter()
            return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
        }

        /** A play button on the lock screen or headphones can start the app from nothing. */
        override fun onPlaybackResumption(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, isForPlayback: Boolean,
        ): ListenableFuture<MediaItemsWithStartPosition> = scope.future {
            openLastBook()
            check(player.state.value.book != null) { "No book to resume" }
            MediaItemsWithStartPosition(List(player.mediaItemCount) { player.getMediaItemAt(it) }, player.place.track, player.place.offsetMs)
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session

    override fun onDestroy() {
        scope.cancel()
        running.value = null
        session.release()
        player.release()
        // The process can end before the next regular attempt.
        appModel.store.retryNow()
        super.onDestroy()
    }

    companion object {
        private val previousChapter = SessionCommand("pg.audiobook.PREVIOUS_CHAPTER", Bundle.EMPTY)
        private val nextChapter = SessionCommand("pg.audiobook.NEXT_CHAPTER", Bundle.EMPTY)
        private val running = MutableStateFlow<BookPlayer?>(null)

        /** For the screens in the same process, which need more than a media session offers. */
        val player: StateFlow<BookPlayer?> = running
    }
}
