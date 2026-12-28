package pg.audiobook.link

import pg.audiobook.domain.BookRecord
import pg.audiobook.domain.Library
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.SyncedPlayer
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.copyFingerprint
import pg.audiobook.domain.furthestProgress
import java.security.MessageDigest

/** Follows the rules of the real player without sound. Time moves only by [listen]. The Mac has the same one. */
@OptIn(ExperimentalStdlibApi::class)
class SimulatedPlayer : SyncedPlayer {
    override var library = Library("phone")
    private var loadedBook: String? = null
    override val openBook: String? get() = loadedBook.takeUnless { isRecognizing }
    override var isRecognizing = false
        private set
    override val openRecord: BookRecord? get() = library.books[openBook]
    var fileMs = 3_600_000L
    override val durations: List<Long?> get() = openRecord?.hashes?.map { fileMs }.orEmpty()
    override var isActive = false
    override var onChange: (PlayerChange) -> Unit = {}
    var isDiskFull = false
    var hasSound = true
    private var position = TrackPosition.START
    private var furthest = TrackPosition.START
    private var anchor = TrackPosition.START

    fun open(vararg files: String) {
        val hashes = files.map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).toHexString() }
        val book = copyFingerprint(hashes)!!
        commit { it.with(book, (it.books[book] ?: BookRecord(0)).copy(hashes = hashes)) }
        loadedBook = book
        load()
        onChange(PlayerChange.OPENED)
    }

    /** As after a restart, while the files are checked again. */
    fun startRecognizing() {
        isRecognizing = true
    }

    fun recognize() {
        isRecognizing = false
        capture()
        onChange(PlayerChange.RECOGNIZED)
    }

    fun seek(track: Int, offsetMs: Long) {
        position = TrackPosition(track, offsetMs)
        anchor = position
        capture()
        onChange(PlayerChange.MOVED)
    }

    /** Periodic saves happen every 5 s, so a shorter stretch stays unsaved until the next event. */
    fun listen(ms: Long) {
        position = position.copy(offsetMs = position.offsetMs + ms)
        furthest = furthestProgress(furthest, anchor, position, durations)
        if (ms < 5_000) return
        capture()
        onChange(PlayerChange.PROGRESS)
    }

    fun play() {
        anchor = position
        isActive = true
        onChange(PlayerChange.STARTED)
    }

    override fun pauseForSync() {
        if (!isActive) return
        isActive = false
        capture()
        onChange(PlayerChange.PAUSED)
    }

    fun edit(change: (BookRecord) -> BookRecord) {
        if (commit { it.with(openBook!!, change(openRecord!!)) }) onChange(PlayerChange.MOVED)
    }

    override fun checkAdvancing(answer: (Boolean) -> Unit) = answer(isActive && hasSound)

    override fun capture(): Boolean {
        val record = openRecord ?: return true
        return save(library.with(openBook!!, record.move(position, furthest, null, 0, library.installation)))
    }

    override fun commit(change: (Library) -> Library): Boolean {
        val before = openRecord
        if (!save(change(library))) return false
        if (openRecord?.place != before?.place || openRecord?.cycle != before?.cycle) load()
        furthest = maxOf(furthest, openRecord?.furthest ?: furthest)
        return true
    }

    private fun save(next: Library): Boolean {
        if (!isDiskFull) library = next
        return !isDiskFull
    }

    private fun load() {
        val record = openRecord ?: return
        position = record.place
        anchor = record.place
        furthest = record.furthest
    }
}
