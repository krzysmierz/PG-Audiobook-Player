package pg.audiobook.media

import android.net.Uri
import android.os.Handler
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import pg.audiobook.domain.Book
import pg.audiobook.domain.HistoryEntry
import pg.audiobook.domain.Listening
import pg.audiobook.domain.PlaybackSettings
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.Progress
import pg.audiobook.domain.SyncedPlayer
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.fitted
import pg.audiobook.domain.globalPosition
import pg.audiobook.domain.isSignificantMove
import pg.audiobook.domain.moved
import pg.audiobook.domain.nextChapter
import pg.audiobook.domain.previousChapter
import pg.audiobook.domain.resumeInBook
import pg.audiobook.domain.skipTarget
import pg.audiobook.domain.toHistory
import pg.audiobook.domain.trackPosition

/** At most this much of the book may be lost in a crash. */
private const val SAVE_EVERY_MS = 5_000L

/** Keeps the listening on disk. The player goes on without waiting, so a failed save is up to the store to repeat. */
interface ListeningStore {
    val installation: String
    fun save(book: Book, listening: Listening, history: List<HistoryEntry>, isPlaying: Boolean)
}

data class PlayerState(
    val book: Book? = null,
    /** The place in it is the last saved one. [BookPlayer.place] tells the current one. */
    val listening: Listening? = null,
    /** Also while the player waits for data. */
    val isPlaying: Boolean = false,
    /** After a big jump, until the user listens there for 30 s or accepts the progress (D-07). */
    val needsConfirmation: Boolean = false,
    /** The end came after a big jump, so only the user can tell whether the book is finished. */
    val asksToFinish: Boolean = false,
    /** Index of the file that cannot be played. */
    val brokenTrack: Int? = null,
)

/** Applies the shared rules of a book for every caller: the app, the lock screen and media keys. Main thread only. */
@OptIn(UnstableApi::class)
class BookPlayer(
    private val exo: ExoPlayer, private val store: ListeningStore, private val now: () -> Long = System::currentTimeMillis,
) : ForwardingPlayer(exo), SyncedPlayer {
    private val handler = Handler(exo.applicationLooper)
    private val states = MutableStateFlow(PlayerState())
    val state: StateFlow<PlayerState> = states
    var settings = PlaybackSettings()

    /** After every change that the other device should know. */
    var onChange: (PlayerChange) -> Unit = {}

    private var progress = Progress(TrackPosition.START, TrackPosition.START)
    private var cover: ByteArray? = null

    /** Jumps add up also when the user comes back from another book. Only this process remembers them. */
    private class Left(val tracks: List<Long>, val listening: Listening, val progress: Progress)

    private val left = mutableMapOf<Long, Left>()

    /**
     * The next seek comes from the app itself, such as the rewind before playing, and is not a jump of the user.
     * Cleared by the event of that seek, which can come after `seekTo` returns.
     */
    private var ownSeek = false

    /** The end of a pause, or its start while the book does not play. */
    private var pausedAtMs = 0L

    /**
     * The place kept while paused. ExoPlayer corrects its own by up to 250 ms a moment after a pause, and saving that
     * would look like a move made by the user.
     */
    private var pausedPlace: TrackPosition? = null

    val place: TrackPosition
        get() = pausedPlace ?: exoPlace

    private val exoPlace get() = TrackPosition(exo.currentMediaItemIndex, exo.currentPosition)

    /** The file being played tells its length before the import has read it. */
    val durationsMs: List<Long?>
        get() {
            val known = states.value.book?.durationsMs.orEmpty()
            val current = exo.currentMediaItemIndex
            if (known.getOrNull(current) != null || exo.duration == C.TIME_UNSET) return known
            return known.mapIndexed { index, duration -> if (index == current) exo.duration else duration }
        }

    private val isAtEnd: Boolean
        get() {
            val last = durationsMs.lastOrNull() ?: return exo.playbackState == Player.STATE_ENDED
            // ExoPlayer moves a seek to the very end back by a fraction of a millisecond.
            return place.track == durationsMs.lastIndex && place.offsetMs >= last - 1
        }

    private val periodicSave = object : Runnable {
        override fun run() {
            capture()
            handler.postDelayed(this, (SAVE_EVERY_MS / maxOf(exo.playbackParameters.speed, 1f)).toLong())
        }
    }
    private val announceChapter = Runnable {
        announce()
        // After it, so that the saved place already lies in the announced chapter.
        capture()
    }

    init {
        exo.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) = updatePlaying()

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                handler.removeCallbacks(periodicSave)
                if (isPlaying) {
                    pausedPlace = null
                    progress = progress.resume(exoPlace)
                    handler.post(periodicSave)
                } else {
                    pausedPlace = exoPlace
                    pausedAtMs = now()
                    progress = progress.listen(exoPlace, durationsMs)
                    capture()
                }
                announce()
                onChange(if (isPlaying) PlayerChange.STARTED else PlayerChange.PAUSED)
            }

            override fun onPlaybackSuppressionReasonChanged(reason: Int) {
                // The system ends a call by itself, so nobody calls play() to go back a little.
                if (reason == Player.PLAYBACK_SUPPRESSION_REASON_NONE && exo.playWhenReady) rewindAfterPause()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED && exo.playWhenReady) reachEnd()
                // Otherwise a seek or a retry after the end or an error would start playing on its own.
                if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) exo.pause()
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w("BookPlayer", "A file cannot be played", error)
                states.update { it.copy(brokenTrack = place.track) }
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                capture()
                onChange(PlayerChange.RATE)
            }

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                val from = TrackPosition(old.mediaItemIndex, old.positionMs)
                val to = TrackPosition(new.mediaItemIndex, new.positionMs)
                // The seek has already changed what ExoPlayer says about playing.
                val wasPlaying = pausedPlace == null
                if (pausedPlace != null || !exo.isPlaying) pausedPlace = to
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    if (ownSeek) progress = progress.resume(to) else jumped(from, to, wasPlaying)
                    ownSeek = false
                }
                if (reason == Player.DISCONTINUITY_REASON_AUTO_TRANSITION) capture()
                announce()
            }
        })
    }

    // Opening

    /** Opens the book at its saved place, paused. The same book only takes over what the import has learned since. */
    fun open(book: Book, cover: ByteArray?) {
        this.cover = cover
        val current = states.value.book
        if (current?.id == book.id) return update(current, book)
        capture()
        exo.pause()
        leave()
        load(book, book.listening.fitted(book.durationsMs))
    }

    private fun leave() {
        val book = states.value.book ?: return
        left[book.id] = Left(book.tracks.map { it.id }, states.value.listening ?: return, progress)
    }

    /** Another library takes over, so nothing of the open book may be saved any more. */
    fun close() {
        states.value = PlayerState()
        left.clear()
        handler.removeCallbacksAndMessages(null)
        exo.pause()
        exo.clearMediaItems()
    }

    private fun update(old: Book, new: Book) {
        val isSameList = old.tracks.map { it.id to it.uri } == new.tracks.map { it.id to it.uri }
        if (isSameList) {
            states.update { it.copy(book = new, listening = it.listening?.fitted(new.durationsMs)) }
            progress = progress.fitted(new.durationsMs)
            pausedPlace = pausedPlace?.fitted(new.durationsMs)
            return announce()
        }
        capture()
        val listening = states.value.listening ?: return
        val wasPlaying = exo.playWhenReady
        leave()
        load(new, (listening.moved(old.tracks, new.tracks) ?: new.listening).fitted(new.durationsMs))
        if (wasPlaying) exo.play()
    }

    private fun load(book: Book, listening: Listening) {
        handler.removeCallbacksAndMessages(null)
        states.value = PlayerState(book, listening)
        pausedAtMs = listening.pausedAtMs
        pausedPlace = listening.place
        val same = left.remove(book.id)?.takeIf {
            it.tracks == book.tracks.map { track -> track.id } && it.listening.place == listening.place && it.listening.furthest == listening.furthest
        }
        progress = same?.progress?.resume(listening.place) ?: Progress.restored(listening.furthest, listening.place, book.durationsMs)
        states.update { it.copy(needsConfirmation = progress.needsConfirmation) }
        ownSeek = false
        exo.setMediaItems(book.tracks.map { it.toMediaItem(book) }, listening.place.track, listening.place.offsetMs)
        exo.setPlaybackSpeed(listening.ratePercent / 100f)
        exo.prepare()
        announce()
        onChange(PlayerChange.OPENED)
    }

    private fun pg.audiobook.domain.Track.toMediaItem(book: Book): MediaItem = MediaItem.Builder()
        .setMediaId("${book.id}/$id")
        .setUri(uri?.let(Uri::parse) ?: Uri.parse("missing:$id"))
        .setMediaMetadata(MediaMetadata.Builder().setTitle(book.title).build())
        .build()

    /** The answer to a play button pressed while the app was not running names the items that are open already. */
    override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) = Unit
    override fun setMediaItems(mediaItems: List<MediaItem>) = Unit
    override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) = Unit

    // Playing

    override fun play() = setPlayWhenReady(true)

    override fun pause() = exo.pause()

    override fun setPlayWhenReady(playWhenReady: Boolean) {
        when {
            !playWhenReady -> exo.pause()
            exo.playWhenReady || states.value.book == null -> Unit
            // A finished book starts over only when the user says so in the app.
            isAtEnd -> if (progress.needsConfirmation) states.update { it.copy(asksToFinish = true) }
            else -> {
                states.update { it.copy(brokenTrack = null) }
                rewindAfterPause()
                if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
                exo.play()
            }
        }
    }

    private fun rewindAfterPause() {
        val book = states.value.book ?: return
        val durations = durationsMs
        val at = place
        val starts = if (book.embeddedChapters.isEmpty()) emptyList() else book.chapterStarts.mapNotNull { globalPosition(durations, it) }
        val interruption = states.value.listening?.interruption?.let { globalPosition(durations, it) }
        val resumed = resumeInBook(durations, at, interruption, maxOf(0, now() - pausedAtMs), starts, settings.rewind) ?: return
        states.update { it.copy(listening = it.listening?.copy(interruption = resumed.interruptionMs?.let { ms -> trackPosition(durations, ms) })) }
        pausedAtMs = now()
        val target = trackPosition(durations, resumed.positionMs) ?: return
        if (resumed.positionMs != globalPosition(durations, at)) moveTo(target)
    }

    private fun moveTo(target: TrackPosition) {
        ownSeek = true
        exo.seekTo(target.track, target.offsetMs)
    }

    private fun reachEnd() {
        progress = progress.listen(exoPlace, durationsMs)
        capture()
        if (progress.needsConfirmation) states.update { it.copy(asksToFinish = true) } else finish()
    }

    // Moving

    /** The answer of the user to a request for a new place, also in another file. */
    fun jump(to: TrackPosition) {
        if (states.value.book == null) return
        exo.seekTo(to.track, to.offsetMs)
        if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
    }

    private fun jumped(from: TrackPosition, to: TrackPosition, wasPlaying: Boolean) {
        val listening = states.value.listening ?: return
        val durations = durationsMs
        if (wasPlaying) progress = progress.listen(from, durations)
        progress = progress.jump(to, durations)
        // The pause counts from the chosen place, so resuming never rewinds away from it.
        pausedAtMs = now()
        val history = if (isSignificantMove(from, to, durations)) listOf(HistoryEntry(listening.cycle, from, progress.furthest, now())) else emptyList()
        states.update { it.copy(listening = listening.copy(interruption = null), asksToFinish = false, brokenTrack = null) }
        capture(history)
        onChange(PlayerChange.MOVED)
    }

    fun skip(deltaMs: Long) {
        skipTarget(durationsMs, place, deltaMs)?.let(::jump)
    }

    fun previousChapter() {
        val book = states.value.book ?: return
        jump(previousChapter(book.chapterStarts, place, durationsMs))
    }

    /** `false` in the last chapter. */
    fun nextChapter(): Boolean = states.value.book?.let { nextChapter(it.chapterStarts, place) }?.let { jump(it) } != null

    override fun seekBack() = skip(-settings.skipBackMs)
    override fun seekForward() = skip(settings.skipForwardMs)
    override fun getSeekBackIncrement() = settings.skipBackMs
    override fun getSeekForwardIncrement() = settings.skipForwardMs
    override fun seekToPrevious() = previousChapter()
    override fun seekToPreviousMediaItem() = previousChapter()
    override fun seekToNext() = nextChapter().let { }
    override fun seekToNextMediaItem() = nextChapter().let { }
    override fun hasPreviousMediaItem() = states.value.book != null
    override fun hasNextMediaItem() = states.value.book?.let { nextChapter(it.chapterStarts, place) } != null

    /** Media3 calls this when play is requested after the end, which must not start the last file again. */
    override fun seekToDefaultPosition() = Unit

    // Decisions of the user

    fun setRate(percent: Int) = exo.setPlaybackSpeed(percent / 100f)

    fun acceptProgress() {
        progress = progress.accept(place)
        states.update { it.copy(asksToFinish = false) }
        capture()
        onChange(PlayerChange.MOVED)
    }

    fun finish() = change { it.finish(store.installation, now()) }

    fun unfinish() = change { it.unfinish(store.installation) }

    /** Opens a new cycle at the beginning. The previous one stays in the history. */
    fun startOver() {
        capture()
        val listening = states.value.listening ?: return
        val book = states.value.book ?: return
        exo.pause()
        val next = listening.startCycle(UUID.randomUUID().toString(), store.installation, now())
        states.value = PlayerState(book, next)
        progress = Progress(next.furthest, next.place)
        pausedAtMs = now()
        pausedPlace = next.place
        moveTo(next.place)
        if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
        store(book, next, listOf(listening.toHistory(now())))
        onChange(PlayerChange.MOVED)
    }

    /** **Cofnij** to a place from the history. The current one takes its position there. */
    fun undo(entry: HistoryEntry, finishedAtMs: Long?, cycleFurthest: TrackPosition?) {
        val wasPlaying = exo.playWhenReady
        exo.pause()
        capture()
        val book = states.value.book ?: return
        val old = states.value.listening ?: return
        val next = old.undo(entry, finishedAtMs, cycleFurthest, store.installation, now())
        take(next)
        store(book, next, if (old.isUntouched) emptyList() else listOf(old.toHistory(now())))
        onChange(PlayerChange.MOVED)
        if (wasPlaying) play()
    }

    // The other device

    override val openBook get() = states.value.book
    override val openListening get() = states.value.listening
    override val isActive get() = states.value.isPlaying

    override fun take(listening: Listening): () -> Unit {
        val book = states.value.book ?: return {}
        val old = states.value.listening ?: return {}
        val oldProgress = progress
        states.update { it.copy(listening = listening) }
        if (listening.place == old.place && listening.cycle == old.cycle) {
            progress = progress.reaching(listening.furthest)
            if (!exo.isPlaying) pausedAtMs = listening.pausedAtMs
        } else {
            exo.pause()
            progress = Progress.restored(listening.furthest, listening.place, book.durationsMs)
            pausedAtMs = listening.pausedAtMs
            pausedPlace = listening.place
            states.update { it.copy(asksToFinish = false, brokenTrack = null) }
            moveTo(listening.place)
            if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
            announce()
        }
        states.update { it.copy(needsConfirmation = progress.needsConfirmation) }
        if (listening.ratePercent != old.ratePercent) exo.setPlaybackSpeed(listening.ratePercent / 100f)
        return {
            take(old)
            progress = oldProgress
            states.update { it.copy(needsConfirmation = progress.needsConfirmation) }
        }
    }

    override suspend fun isAdvancing(): Boolean {
        val from = place
        repeat(10) {
            delay(100)
            if (place.track > from.track || place.offsetMs - from.offsetMs > 50) return exo.isPlaying
        }
        return false
    }

    fun retryBrokenTrack() = play()

    fun skipBrokenTrack() {
        val next = (states.value.brokenTrack ?: return) + 1
        if (next >= exo.mediaItemCount) return
        jump(TrackPosition(next, 0))
        play()
    }

    private fun change(edit: (Listening) -> Listening) {
        capture()
        val book = states.value.book ?: return
        val next = edit(states.value.listening ?: return)
        states.update { it.copy(listening = next, asksToFinish = false) }
        store(book, next)
        onChange(PlayerChange.MOVED)
    }

    // Saving

    override fun saveNow() = capture()

    private fun capture(history: List<HistoryEntry> = emptyList()) {
        val book = states.value.book ?: return
        val old = states.value.listening ?: return
        val at = place
        val durations = durationsMs
        if (exo.isPlaying) progress = progress.listen(at, durations)
        val interruption = old.interruption?.takeIf { at < it }
        val rate = (exo.playbackParameters.speed * 100).roundToInt()
        val next = old.move(at, progress.furthest, interruption, if (exo.isPlaying) now() else pausedAtMs, store.installation)
            .withRate(rate, store.installation)
        states.update { it.copy(listening = next, needsConfirmation = progress.needsConfirmation) }
        if (next == old && history.isEmpty()) return
        store(book, next, history)
        if (exo.isPlaying) onChange(PlayerChange.PROGRESS)
    }

    private fun store(book: Book, listening: Listening, history: List<HistoryEntry> = emptyList()) =
        store.save(book, listening, history, exo.isPlaying)

    // What the system shows

    private fun updatePlaying() {
        val isPlaying = exo.isPlaying || (exo.playWhenReady && exo.playbackState == Player.STATE_BUFFERING)
        if (states.value.isPlaying != isPlaying) states.update { it.copy(isPlaying = isPlaying) }
    }

    /** Puts the chapter on the lock screen, which otherwise knows only files. */
    private fun announce() {
        handler.removeCallbacks(announceChapter)
        val book = states.value.book ?: return
        val index = exo.currentMediaItemIndex
        if (index >= exo.mediaItemCount) return
        val at = place
        val title = book.chapterIndex(at)?.let { book.chapters[it].title } ?: book.author
        val metadata = MediaMetadata.Builder().setTitle(book.title).setArtist(title).setAlbumTitle(book.title)
            .apply { cover?.let { setArtworkData(it, MediaMetadata.PICTURE_TYPE_FRONT_COVER) } }.build()
        val item = exo.getMediaItemAt(index)
        if (item.mediaMetadata != metadata) exo.replaceMediaItem(index, item.buildUpon().setMediaMetadata(metadata).build())
        val next = nextChapter(book.chapterStarts, at)?.takeIf { it.track == at.track } ?: return
        if (exo.isPlaying) handler.postDelayed(announceChapter, ((next.offsetMs - at.offsetMs) / exo.playbackParameters.speed).toLong() + 50)
    }

    /** The last place must reach the store before the process can end. */
    override fun release() {
        capture()
        handler.removeCallbacksAndMessages(null)
        super.release()
    }
}
