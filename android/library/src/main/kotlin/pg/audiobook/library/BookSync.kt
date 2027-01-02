package pg.audiobook.library

import android.util.Log
import kotlinx.coroutines.CancellationException
import pg.audiobook.domain.Book
import pg.audiobook.domain.Copies
import pg.audiobook.domain.SharedPart
import pg.audiobook.domain.SharedSeries
import pg.audiobook.domain.SyncChange
import pg.audiobook.domain.SyncResult
import pg.audiobook.domain.SyncedBook
import pg.audiobook.domain.SyncedBooks
import pg.audiobook.domain.SyncedPlayer
import pg.audiobook.domain.moved

/**
 * Connects synchronization with the library and the player. The player owns the listening of the open book, the database
 * that of all others. Main thread only.
 */
class BookSync(
    private val library: Library, private val shared: SharedLibrary, private val player: () -> SyncedPlayer?,
    /** The disk has refused a place, which lives only in memory. Until it is saved, nothing from the other device may replace it. */
    private val isNotSaved: () -> Boolean,
    /** A book that is not in the player has another listening now. */
    private val onChanged: suspend (Long) -> Unit,
) : SyncedBooks {
    override val installation get() = library.installation
    override val openId get() = player()?.openBook?.id
    override suspend fun uidOf(id: Long) = attempt { shared.uidOf(id) }
    override val isPlaying get() = player()?.isActive == true
    override fun pause() = player()?.pause() ?: Unit
    override suspend fun isAdvancing() = player()?.isAdvancing() == true

    override suspend fun open(): SyncedBook? {
        return uidOf(openId ?: return null)?.let { find(it) }
    }

    override suspend fun find(uid: String): SyncedBook? {
        val found = attempt { shared.opened(uid) } ?: return null
        val playing = player()?.takeIf { it.openBook?.id == found.first.id } ?: return found.second
        playing.saveNow()
        return live(playing, found)
    }

    /** With what the player knows. Null while it still has another list of files. */
    private fun live(player: SyncedPlayer, found: Pair<Book, SyncedBook>): SyncedBook? {
        val open = player.openBook ?: return null
        val listening = player.openListening?.moved(open.tracks, found.first.tracks) ?: return null
        return found.second.copy(listening = listening, isOpen = true, isPlaying = player.isActive)
    }

    override suspend fun touched() = attempt { shared.touchedBooks() }.orEmpty()

    override suspend fun change(uid: String, asLastSaved: Boolean, edit: (SyncedBook) -> SyncChange?): Boolean {
        if (isNotSaved()) return false
        var found: Pair<Book, SyncedBook>? = null
        if (!succeeds { found = shared.opened(uid) }) return false
        val (book) = found ?: return true
        val playing = player()
        if (playing != null && playing.openBook?.id == book.id) return changeOpen(playing, found!!, asLastSaved, edit)
        return succeeds { shared.change(uid, edit) }.also { if (it) onChanged(book.id) }
    }

    private suspend fun changeOpen(player: SyncedPlayer, found: Pair<Book, SyncedBook>, asLastSaved: Boolean, edit: (SyncedBook) -> SyncChange?): Boolean {
        if (!asLastSaved) player.saveNow()
        val open = player.openBook ?: return false
        val before = player.openListening ?: return false
        val now = live(player, found) ?: return false
        // Written also without a change, because the other device may hear about the current place only when it is on disk.
        val change = edit(now) ?: if (asLastSaved) return true else SyncChange(now.listening, conflict = now.conflict)
        val next = change.listening.moved(found.first.tracks, open.tracks) ?: return false
        // Before the disk answers, so that a save of the player started meanwhile already contains this change.
        val takeBack = if (next != before) player.take(next) else null
        val saving = shared.saveOpen(found.first, change, player.isActive)
        if (succeeds { saving.await() }) return true
        if (player.openBook?.id == open.id && player.openListening == next) takeBack?.invoke()
        return false
    }

    override suspend fun outcome(command: String): SyncResult? = attempt { shared.outcome(command) }
    override suspend fun keep(command: String, result: SyncResult) {
        succeeds { shared.saveOutcome(command, result) }
    }

    override suspend fun received(): Map<String, Long> = attempt { shared.received() }.orEmpty()
    override suspend fun changedSince(seq: Long): SharedSeries? = attempt { shared.changedSince(seq) }
    override suspend fun copies(): Map<String, Copies> = attempt { shared.copies() }.orEmpty()
    override suspend fun cover(hash: String): ByteArray? = attempt { shared.cover(hash) }
    override suspend fun missingCovers(part: SharedPart): List<String> = attempt { shared.missingCovers(part) }.orEmpty()
    override suspend fun saveCover(hash: String, jpeg: ByteArray) = succeeds { shared.saveCover(hash, jpeg) }

    override suspend fun take(part: SharedPart, from: String): Boolean {
        val refused = attempt { shared.refused(part) } ?: return false
        refused.forEach { removal ->
            val isSaved = change(removal.uid) { SyncChange(it.listening.outlasting(removal.revision, installation), conflict = it.conflict) }
            if (!isSaved) return false
        }
        return succeeds { shared.apply(part, from) }
    }

    private suspend fun succeeds(work: suspend () -> Unit) = attempt { work() } != null

    private suspend fun <T> attempt(work: suspend () -> T): T? = try {
        work()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("BookSync", "The library refused", e)
        null
    }
}
