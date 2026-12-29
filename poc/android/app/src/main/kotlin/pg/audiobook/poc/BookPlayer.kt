package pg.audiobook.poc

import android.os.Handler
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import pg.audiobook.domain.BookRecord
import pg.audiobook.domain.Library
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.Revision
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.SyncedPlayer
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.copyFingerprint
import pg.audiobook.domain.furthestProgress
import pg.audiobook.domain.globalPosition
import pg.audiobook.domain.resumeInBook
import pg.audiobook.domain.skipTarget
import pg.audiobook.domain.trackPosition

fun SavedTrack.toMediaItem(): MediaItem = MediaItem.Builder()
    .setMediaId(uri)
    .setUri(uri)
    .setRequestMetadata(MediaItem.RequestMetadata.Builder().setMediaUri(android.net.Uri.parse(uri)).build())
    .setMediaMetadata(MediaMetadata.Builder().setTitle(title).setDurationMs(durationMs).build())
    .build()

val Player.trackDurationsMs: List<Long?>
    get() = List(mediaItemCount) { getMediaItemAt(it).mediaMetadata.durationMs }

val Player.trackPosition: TrackPosition
    get() = TrackPosition(currentMediaItemIndex, currentPosition)

private val Player.isInLastTrack: Boolean
    get() = currentMediaItemIndex == mediaItemCount - 1

enum class StorageProblem { UNREADABLE, NOT_SAVED }

/** Applies the shared book rules for every caller: app UI, lock screen and media keys. */
@OptIn(UnstableApi::class)
class BookPlayer(
    private val exo: ExoPlayer, private val store: StateStore, private val copies: CopyReader, private val device: PhoneDevice,
) : ForwardingPlayer(exo), SyncedPlayer {
    private val handler = Handler(exo.applicationLooper)
    private var interruptionMs: Long? = null
    private var pausedAt = System.currentTimeMillis()
    private var rewinding = false
    private var resumeOnceOpened = false

    /**
     * The place kept while paused. ExoPlayer corrects its own by up to 250 ms a moment after a pause, and saving that
     * would look like a move made by the user.
     */
    private var pausedPlace: TrackPosition? = null
    private val place: TrackPosition
        get() = begun?.place ?: pausedPlace ?: exo.trackPosition

    /** The own place and speed while the sound from another place is not saved yet. */
    private class Begun(val place: TrackPosition, val speed: Float)

    private var begun: Begun? = null

    override var library = Library(UUID.randomUUID().toString())
        private set
    private val openBooks = MutableStateFlow<String?>(null)
    val book: StateFlow<String?> = openBooks
    override var openBook: String? by openBooks::value
        private set
    override val isRecognizing: Boolean
        get() = exo.mediaItemCount > 0 && openBook == null
    private val records = MutableStateFlow<BookRecord?>(null)
    val record: StateFlow<BookRecord?> = records
    override var openRecord: BookRecord? by records::value
        private set
    override var onChange: (PlayerChange) -> Unit = {}
    override var onPlayRequest: () -> Boolean = { false }
    override val durations: List<Long?>
        get() = durationsMs
    override val isActive: Boolean
        get() = begun == null && exo.playWhenReady && (exo.playbackState == Player.STATE_READY || exo.playbackState == Player.STATE_BUFFERING)

    private val activity = MutableStateFlow(false)
    val active: StateFlow<Boolean> = activity
    private var reportedActive by activity::value
    private var furthest = TrackPosition.START

    /** Where the current stretch of listening began. */
    private var anchor = TrackPosition.START

    /** Whether the user picked a place in this book since opening it. Pressing play alone picks nothing. */
    private var hasChosenPlace = false
    private var hasChosenRate = false
    private var digests: List<FileDigest>? = null

    /** The copy that the saved record belongs to, until its files are checked again. */
    private var expectedBook: String? = null
    private val reader = Executors.newSingleThreadExecutor { work ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            work.run()
        }, "copies")
    }

    /** Apart from [reader], which can be busy with another book for half a minute. */
    private val checks = Executors.newSingleThreadExecutor()
    private var wasUnreadable = false
    private var identification = 0
    private var identifying = false

    /** What happened to a book before its files were recognized. */
    private class Draft(
        val record: BookRecord,
        /** The copy that the record belongs to, unless its files have changed since. */
        val expectedBook: String?,
        val hasChosenPlace: Boolean, val hasChosenRate: Boolean, val durationsMs: List<Long?>,
    )

    /** Books closed before they were recognized. The reader goes on with them before it starts the next one. */
    private val closed = mutableMapOf<Int, Draft>()

    var onStorageProblemChanged: () -> Unit = {}
    var storageProblem: StorageProblem? = null
        private set(value) {
            if (field == value) return
            field = value
            onStorageProblemChanged()
        }

    private val periodicSave = object : Runnable {
        override fun run() {
            save()
            onChange(PlayerChange.PROGRESS)
            // At most 5 s of the book may be lost in a crash, so faster playback saves more often.
            handler.postDelayed(this, (5_000 / maxOf(playbackParameters.speed, 1f)).toLong())
        }
    }

    init {
        restore()
        device.observe(handler) { onChange(PlayerChange.DISTURBED) }
        exo.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (begun != null) return
                handler.removeCallbacks(periodicSave)
                pausedPlace = if (isPlaying) null else exo.trackPosition
                if (isPlaying) {
                    handler.post(periodicSave)
                    // Reported before the sound when the file had to load first. The Mac asks again only after a new report.
                    if (reportedActive) onChange(PlayerChange.STARTED)
                } else {
                    pausedAt = System.currentTimeMillis()
                    save()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                // Pausing by the user goes through setPlayWhenReady, so this is a call or another player.
                if (begun != null && !playWhenReady) onChange(PlayerChange.DISTURBED)
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (resumeOnceOpened && playbackState != Player.STATE_BUFFERING) {
                    resumeOnceOpened = false
                    if (exo.playWhenReady && playbackState != Player.STATE_IDLE) return resume()
                }
                // Otherwise a seek or a retry after the end or an error would start playing on its own.
                if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE) exo.pause()
            }

            override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
                handler.removeCallbacks(periodicSave)
                val isOwnChange = ratePercent != openRecord?.ratePercent
                if (isOwnChange) hasChosenRate = true
                if (exo.isPlaying) periodicSave.run() else save()
                if (isOwnChange) onChange(PlayerChange.RATE)
            }

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (!exo.isPlaying) pausedPlace = TrackPosition(new.mediaItemIndex, new.positionMs)
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                if (!rewinding) countProgress(TrackPosition(old.mediaItemIndex, old.positionMs))
                anchor = TrackPosition(new.mediaItemIndex, new.positionMs)
                // A seek from a listener can deliver this event after seekTo returns.
                if (rewinding) {
                    rewinding = false
                } else {
                    hasChosenPlace = true
                    onPositionChosen()
                }
            }

            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                if (reason != Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) return
                startBook()
                exo.pause()
                onPositionChosen(PlayerChange.OPENED)
                identify()
            }

            override fun onEvents(player: Player, events: Player.Events) {
                if (begun != null || isActive == reportedActive) return
                reportedActive = isActive
                save()
                onChange(if (reportedActive) PlayerChange.STARTED else PlayerChange.PAUSED)
                if (reportedActive && openBook == null) identify()
            }
        })
        identify()
    }

    private fun startBook() {
        begun?.let { exo.setPlaybackSpeed(it.speed) }
        begun = null
        identification++
        identifying = false
        openBook = null
        expectedBook = null
        openRecord = null
        digests = null
        pausedPlace = null
        hasChosenPlace = false
        hasChosenRate = false
        furthest = TrackPosition.START
        anchor = TrackPosition.START
    }

    /** The pause counts from the last chosen place, so resuming never rewinds away from it. */
    private fun onPositionChosen(change: PlayerChange = PlayerChange.MOVED) {
        interruptionMs = null
        pausedAt = System.currentTimeMillis()
        save()
        onChange(change)
    }

    /** Another book is about to open. What the user did to an unrecognized one is saved once its files are known. */
    private fun closeBook() {
        save()
        val draft = draft() ?: return
        val isUntouched = draft.expectedBook == null && !draft.hasChosenPlace && !draft.hasChosenRate &&
            draft.record.place == TrackPosition.START
        if (openBook != null || isUntouched) return
        identify()
        closed[identification] = draft
    }

    private fun draft() = openRecord?.let { Draft(it, expectedBook, hasChosenPlace, hasChosenRate, durationsMs) }

    override fun setMediaItems(mediaItems: List<MediaItem>) {
        closeBook()
        super.setMediaItems(mediaItems)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, resetPosition: Boolean) {
        closeBook()
        super.setMediaItems(mediaItems, resetPosition)
    }

    override fun setMediaItems(mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long) {
        closeBook()
        super.setMediaItems(mediaItems, startIndex, startPositionMs)
    }

    override fun play() = playWhenReady(true)

    override fun pause() = playWhenReady(false)

    override fun setPlayWhenReady(playWhenReady: Boolean) = playWhenReady(playWhenReady)

    private fun playWhenReady(play: Boolean) {
        when {
            // The user gives up a start that is not saved yet.
            begun != null -> if (!play) onChange(PlayerChange.PAUSED)
            !play -> exo.pause()
            exo.playWhenReady || !onPlayRequest() -> startListening()
        }
    }

    override fun startListening() {
        rewindBeforeResume()
        exo.play()
    }

    // Start after a transfer

    override val needsTap get() = device.needsTap
    override val hasOtherSound get() = !exo.isPlaying && device.hasSound

    override fun checkReadiness(place: TrackPosition, answer: (SyncRefusal?) -> Unit) {
        device.stayAwake()
        val digest = digests?.getOrNull(place.track) ?: return answer(SyncRefusal.FILE_UNAVAILABLE)
        if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
        val uri = exo.getMediaItemAt(place.track).mediaId
        checks.execute {
            val refusal = copies.refusal(uri, digest)
            handler.post { answer(refusal ?: device.refusal) }
        }
    }

    override fun begin(place: TrackPosition, ratePercent: Int, grows: () -> Unit) {
        val own = Begun(this.place, exo.playbackParameters.speed)
        begun = own
        resumeOnceOpened = false
        rewinding = true
        exo.setPlaybackSpeed(ratePercent / 100f)
        exo.seekTo(place.track, place.offsetMs)
        if (exo.playbackState == Player.STATE_IDLE) exo.prepare()
        exo.play()
        reportGrowth(own, TrackPosition(place.track, place.offsetMs + 50), grows)
    }

    /** Only a growing position proves that there is sound. [stopBegun] ends the wait when the time runs out. */
    private fun reportGrowth(own: Begun, target: TrackPosition, grows: () -> Unit) {
        if (begun !== own) return
        if (exo.isPlaying && exo.trackPosition > target) return grows()
        handler.postDelayed({ reportGrowth(own, target, grows) }, 10)
    }

    override fun keepBegun(change: (Library) -> Library): Boolean {
        val own = begun ?: return false
        val next = change(library)
        val record = next.books[openBook] ?: return false
        val before = Triple(interruptionMs, pausedAt, furthest)
        interruptionMs = record.interruption?.let { globalPosition(durationsMs, it) }
        pausedAt = System.currentTimeMillis()
        furthest = record.furthest
        begun = null
        if (!persist(next, record, record.place, record.ratePercent / 100f)) {
            interruptionMs = before.first
            pausedAt = before.second
            furthest = before.third
            begun = own
            return false
        }
        anchor = record.place
        pausedPlace = null
        handler.removeCallbacks(periodicSave)
        handler.post(periodicSave)
        reportedActive = isActive
        onChange(PlayerChange.STARTED)
        return true
    }

    override fun stopBegun() {
        val own = begun ?: return
        exo.pause()
        exo.setPlaybackSpeed(own.speed)
        rewinding = true
        exo.seekTo(own.place.track, own.place.offsetMs)
        pausedPlace = own.place
        begun = null
    }

    override fun seekBack() = skip(-seekBackIncrement)

    override fun seekForward() = skip(seekForwardIncrement)

    /** Media3 calls this when play is requested after the end. Its default would restart only the last file. */
    override fun seekToDefaultPosition() {
        if (exo.playbackState == Player.STATE_ENDED) startOver() else super.seekToDefaultPosition()
    }

    /** A leftover periodic save would overwrite the position kept by the next service instance. */
    override fun release() {
        handler.removeCallbacksAndMessages(null)
        identification++
        reader.shutdownNow()
        checks.shutdownNow()
        device.release()
        super.release()
    }

    fun save() {
        capture()
    }

    override fun capture(): Boolean {
        if (exo.mediaItemCount == 0 || begun != null) return true
        val position = place
        countProgress(position)
        val record = (openRecord ?: BookRecord(pausedAt, position, furthest))
            .move(position, furthest, interruptionPlace, if (exo.isPlaying) System.currentTimeMillis() else pausedAt, library.installation)
            .withRate(ratePercent, library.installation)
        return persist(library, record, position)
    }

    override fun commit(change: (Library) -> Library): Boolean {
        val next = change(library)
        return apply(next, next.books[openBook] ?: openRecord)
    }

    override fun pauseForSync() {
        exo.pause()
        pausedAt = System.currentTimeMillis()
        save()
    }

    override fun checkAdvancing(answer: (Boolean) -> Unit) {
        val first = exo.trackPosition
        if (!exo.isPlaying) return answer(false)
        handler.postDelayed({ answer(exo.isPlaying && exo.trackPosition > first) }, 200)
    }

    /** **Cofnij** returns to the place replaced last by the other device or by starting over. */
    fun undo() {
        if (capture() && edit { it.undo(library.installation, System.currentTimeMillis()) }) onChange(PlayerChange.MOVED)
    }

    private fun edit(change: (BookRecord) -> BookRecord): Boolean = openRecord?.let { apply(library, change(it)) } == true

    /** Saves first, so the player never stands in a place that the disk refused. */
    private fun apply(next: Library, record: BookRecord?): Boolean {
        val old = openRecord
        if (record == null || old == null || exo.mediaItemCount == 0) return persist(next, record, place)
        val moves = record.place != old.place || record.cycle != old.cycle
        val end = durationsMs.getOrNull(record.place.track)
        val target = if (moves) record.place.copy(offsetMs = minOf(record.place.offsetMs, end ?: Long.MAX_VALUE)) else place
        val before = Triple(interruptionMs, pausedAt, furthest)
        furthest = if (record.cycle == old.cycle) maxOf(furthest, record.furthest) else record.furthest
        if (moves) {
            interruptionMs = record.interruption?.let { globalPosition(durationsMs, it) }
            pausedAt = record.pausedAtMs
        }
        if (!persist(next, record, target, record.ratePercent / 100f)) {
            interruptionMs = before.first
            pausedAt = before.second
            furthest = before.third
            return false
        }
        if (moves) {
            resumeOnceOpened = false
            rewinding = true
            if (!exo.isPlaying) pausedPlace = target
            exo.seekTo(target.track, target.offsetMs)
        }
        if (record.ratePercent != ratePercent) exo.setPlaybackSpeed(record.ratePercent / 100f)
        return true
    }

    private val speed: Float
        get() = begun?.speed ?: exo.playbackParameters.speed

    private val ratePercent: Int
        get() = (speed * 100).roundToInt()

    private val interruptionPlace: TrackPosition?
        get() = interruptionMs?.let { trackPosition(durationsMs, it) }

    private fun countProgress(position: TrackPosition) {
        furthest = furthestProgress(furthest, anchor, position, durationsMs)
    }

    private fun persist(
        next: Library, record: BookRecord?, position: TrackPosition, speed: Float = this.speed,
    ): Boolean {
        val book = openBook
        val whole = if (book != null && record != null) next.with(book, record) else next
        val tracks = List(exo.mediaItemCount) {
            val item = exo.getMediaItemAt(it)
            SavedTrack(item.mediaId, item.mediaMetadata.title.toString(), item.mediaMetadata.durationMs)
        }
        val now = if (exo.isPlaying) System.currentTimeMillis() else pausedAt
        try {
            store.save(
                SavedState(
                    tracks, position.track, position.offsetMs, speed, interruptionMs, now, whole, book ?: expectedBook, record,
                    digests, hasChosenPlace = hasChosenPlace, hasChosenRate = hasChosenRate,
                ),
            )
        } catch (e: IOException) {
            Log.e("BookPlayer", "Position not saved", e)
            storageProblem = StorageProblem.NOT_SAVED
            return false
        }
        // Synchronization can save before the user opens anything, so the warning would vanish unseen.
        storageProblem = StorageProblem.UNREADABLE.takeIf { wasUnreadable && tracks.isEmpty() }
        library = whole
        openRecord = record
        return true
    }

    // Recognizing the copy

    private fun identify() {
        if (exo.mediaItemCount == 0 || identifying) return
        identifying = true
        val request = ++identification
        val uris = List(exo.mediaItemCount) { exo.getMediaItemAt(it).mediaId }
        val known = digests.orEmpty()
        reader.execute {
            val found = copies.digest(uris, known)
            val isExpectedCopy = found == null && copies.hasNoOtherFiles(uris, known)
            handler.post {
                val draft = closed.remove(request)
                if (request == identification) {
                    identifying = false
                    if (found != null) identified(found)
                } else if (draft != null) {
                    val expected = library.books[draft.expectedBook]?.hashes?.takeIf { isExpectedCopy }
                    (found?.map { it.hash } ?: expected)?.let { keep(draft, it) }
                }
            }
        }
    }

    private fun keep(draft: Draft, hashes: List<String>) {
        val book = copyFingerprint(hashes) ?: return
        persist(library.with(book, resolved(draft, book, hashes)), openRecord, place)
    }

    private fun resolved(draft: Draft, book: String, hashes: List<String>): BookRecord {
        val me = library.installation
        val mine = draft.record
        val known = library.books[book]?.takeIf { it.fits(hashes.size) }
        return when {
            book == draft.expectedBook -> mine
            // The files were replaced with this copy, and the draft describes the previous one.
            known != null && draft.expectedBook != null -> known
            known != null -> known.reopened(
                mine, draft.hasChosenPlace, draft.hasChosenRate, me, System.currentTimeMillis(), draft.durationsMs,
            )
            // Replaced files are another copy, so the revisions of the previous one say nothing about it.
            draft.expectedBook != null || mine.revision == Revision() ->
                BookRecord(mine.pausedAtMs, mine.place, mine.furthest, mine.interruption).withRate(mine.ratePercent, me)
                    .let { if (mine.place == TrackPosition.START) it else it.touch(me) }
            else -> mine
        }.copy(hashes = hashes)
    }

    private fun identified(found: List<FileDigest>) {
        val hashes = found.map { it.hash }
        val book = copyFingerprint(hashes) ?: return
        if (!capture()) return
        val record = resolved(draft() ?: return, book, hashes)
        val before = Triple(digests, openBook, expectedBook)
        val counted = furthest
        // The progress counted so far can belong to another copy, and the record already holds what is valid.
        furthest = record.furthest
        digests = found
        openBook = book
        expectedBook = book
        if (apply(library, record)) return onChange(PlayerChange.RECOGNIZED)
        digests = before.first
        openBook = before.second
        expectedBook = before.third
        furthest = counted
    }

    private fun restore() {
        val state = try {
            store.load() ?: return
        } catch (e: IOException) {
            Log.e("BookPlayer", "Position not restored", e)
            storageProblem = StorageProblem.UNREADABLE
            wasUnreadable = true
            return
        }
        state.library?.let { library = it }
        if (state.tracks.isEmpty()) return
        interruptionMs = state.interruptionMs
        pausedAt = state.pausedAt
        expectedBook = state.openBook
        digests = state.digests
        hasChosenPlace = state.hasChosenPlace
        hasChosenRate = state.hasChosenRate
        // Without a record the whole way to the saved position counts as listened, because nothing says otherwise.
        val place = TrackPosition(state.track, state.offsetMs)
        val record = (state.record ?: BookRecord(state.pausedAt, place))
            .withRate((state.rate * 100).roundToInt(), library.installation)
        openRecord = record
        furthest = record.furthest
        anchor = place
        exo.setMediaItems(state.tracks.map { it.toMediaItem() }, state.track, state.offsetMs)
        exo.setPlaybackSpeed(state.rate)
        exo.prepare()
    }

    /** The end of the book comes from the opened file, because the imported duration may be missing or inexact. */
    private val durationsMs: List<Long?>
        get() {
            val imported = exo.trackDurationsMs
            return if (exo.isInLastTrack && exo.duration != C.TIME_UNSET) imported.dropLast(1) + exo.duration else imported
        }

    private fun rewindBeforeResume() {
        if (exo.playWhenReady || exo.mediaItemCount == 0) return
        // The imported duration can be too short or too long. Wait for the last file to open.
        resumeOnceOpened = exo.isInLastTrack && exo.playbackState == Player.STATE_BUFFERING &&
            exo.duration == C.TIME_UNSET
        if (!resumeOnceOpened) resume()
    }

    private fun resume() {
        val durations = durationsMs
        val position = exo.trackPosition
        // ExoPlayer moves a seek to the very end back by a fraction of a millisecond.
        val atEnd = exo.isInLastTrack && exo.duration != C.TIME_UNSET && position.offsetMs >= exo.duration - 1
        if (atEnd || exo.playbackState == Player.STATE_ENDED) return startOver()
        val pauseMs = maxOf(0, System.currentTimeMillis() - pausedAt)
        val resumed = resumeInBook(durations, position, interruptionMs, pauseMs) ?: return
        interruptionMs = resumed.interruptionMs
        if (resumed.positionMs != globalPosition(durations, position)) {
            val target = trackPosition(durations, resumed.positionMs) ?: return
            rewinding = true
            exo.seekTo(target.track, target.offsetMs)
        }
    }

    private fun startOver() {
        val started = edit { it.startCycle(UUID.randomUUID().toString(), library.installation, System.currentTimeMillis()) }
        if (started) onChange(PlayerChange.MOVED) else exo.seekTo(0, 0)
    }

    private fun skip(deltaMs: Long) {
        val durations = durationsMs
        skipTarget(durations, exo.trackPosition, deltaMs)?.let { seekToGlobal(durations, it) }
    }

    private fun seekToGlobal(durations: List<Long?>, globalMs: Long) {
        trackPosition(durations, globalMs)?.let { exo.seekTo(it.track, it.offsetMs) }
    }
}
