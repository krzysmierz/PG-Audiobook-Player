package pg.audiobook.library

import android.util.Log
import androidx.sqlite.SQLiteException
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import pg.audiobook.domain.Book
import pg.audiobook.domain.ChapterStart
import pg.audiobook.domain.Copies
import pg.audiobook.domain.HistoryEntry
import pg.audiobook.domain.Listening
import pg.audiobook.domain.PlaybackSettings
import pg.audiobook.domain.Revision
import pg.audiobook.domain.RewindRule
import pg.audiobook.domain.Track
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.fileName
import pg.audiobook.domain.moved
import pg.audiobook.domain.toHistory

private const val DAY_MS = 24 * 3_600_000L
private const val HISTORY_MS = 90 * DAY_MS

/** Why a book needs attention, from the worst. */
enum class BookProblem { GONE, CHANGED, DAMAGED, INCOMPLETE }

data class LibraryBook(
    val id: Long, val title: String, val author: String?, val coverHash: String?, val lengthMs: Long?, val placeMs: Long?,
    val furthestMs: Long?, val isStarted: Boolean, val isFinished: Boolean, val isShelved: Boolean, val ratePercent: Int,
    val addedAtMs: Long, val listenedAtMs: Long?, val files: Int, val problem: BookProblem?,
    /** The name of the book for the other device. Null until all files have been read. */
    val uid: String?,
    /** Files of the book on this device, also those that cannot be reached now. Without them the book is only known from the other one. */
    val hasCopy: Boolean, val partnerCopy: Copies?,
    /** The [uid] of another recording that the user counts as the same book. */
    val linked: String?,
) {
    val isOnPartner get() = partnerCopy == Copies.PARTIAL || partnerCopy == Copies.COMPLETE
}

enum class FileState { READY, NEW, CHANGED, DAMAGED, MISSING }

/** For the list of files of a book. */
data class TrackFile(val name: String, val durationMs: Long?, val state: FileState)

data class BookFile(val trackId: Long, val sourceId: Long, val location: String, val path: String, val size: Long)

/** An entry of **Historia pozycji**. [finishedAtMs] is the end of its cycle and [cycleFurthest] the progress in it. */
data class PastPlace(val id: String, val entry: HistoryEntry, val finishedAtMs: Long?, val cycleFurthest: TrackPosition?, val isUndone: Boolean)

/** Another copy of the same book has taken its place. */
class BookGone : IllegalStateException("The book is no longer in the library")

/** The only way to the data. Every task runs on one thread, in the order of the calls. */
class Library(private val database: Database, private val now: () -> Long = System::currentTimeMillis) {
    private val queue = Executors.newSingleThreadExecutor { Thread(it, "library") }.asCoroutineDispatcher()
    /** One refused save must not cancel the later ones. */
    private val scope = CoroutineScope(queue + SupervisorJob())
    private val version = MutableStateFlow(0)
    private val listened = MutableStateFlow(0)

    /** Grows after every change except for listening. */
    val changes: StateFlow<Int> = version

    /** Grows with every saved place, so every few seconds while a book plays. */
    val saves: StateFlow<Int> = listened

    private val numbered = MutableStateFlow(0)

    /** Grows after every change that the other device gets as a record, such as a new place in the history. */
    val sharedChanges: StateFlow<Int> = numbered

    /** Counts the own changes in revisions. A restored copy gets another one. */
    @Volatile
    lateinit var installation: String
        private set

    suspend fun open() = opening { database.open() }

    suspend fun restore(backup: Backup) = opening { database.restore(backup) }

    suspend fun startEmpty() = opening {
        database.setAside()
        database.open()
    }

    private suspend fun opening(open: () -> Unit) = withContext(queue) {
        open()
        joined.clear()
        installation = database.session.one("SELECT installation FROM meta") { it.getText(0) }!!
        try {
            // For books imported before their speeds had revisions, and before the player opens one of them.
            database.session.run { transaction { claimRates() } }
        } catch (e: SQLiteException) {
            Log.w("Library", "The disk refused, so the next start tries again", e)
        }
        changed()
    }

    suspend fun close() = withContext(queue) { database.close() }
    suspend fun isOpen() = withContext(queue) { database.isOpen }

    /** Only those that can be restored. */
    suspend fun backups(): List<Backup> = withContext(queue) { database.backups().filter(database::isIntact) }
    suspend fun backUp() = withContext(queue) { database.backUp() }

    suspend fun backUpDaily() = withContext(queue) {
        if (now() - (database.backups().firstOrNull(database::isIntact)?.atMs ?: 0) >= DAY_MS) database.backUp()
    }

    internal suspend fun <T> read(block: Session.() -> T): T = withContext(queue) { database.session.block() }

    internal suspend fun <T> write(block: Session.() -> T): T =
        withContext(queue) { database.session.run { transaction { block() } } }.also { changed() }

    /** Like [write], for what only the listening and the other device see. */
    internal suspend fun <T> saving(block: Session.() -> T): T = savingLater(block).await()

    /** Queued at once, in the order of the calls. Fails when the disk refuses. */
    internal fun <T> savingLater(block: Session.() -> T): Deferred<T> = scope.async {
        database.session.run {
            val before = long("SELECT seq FROM meta")
            val result = transaction { block() }
            if (long("SELECT seq FROM meta") != before) numbered.update { it + 1 }
            result
        }.also { listened.update { it + 1 } }
    }

    private fun changed() {
        version.update { it + 1 }
        numbered.update { it + 1 }
    }

    // Lists

    suspend fun books(): List<LibraryBook> = read {
        fun knownSum(before: String) = "(SELECT CASE WHEN count(*) = count(duration_ms) THEN coalesce(sum(duration_ms), 0) END FROM track " +
            "WHERE edition_id = e.id $before)"
        fun filesIn(states: String) = "(SELECT count(DISTINCT cf.track_id) FROM copy_file cf JOIN file f ON f.id = cf.file_id " +
            "JOIN source s ON s.id = f.source_id WHERE cf.edition_id = e.id AND f.state IN ($states) AND s.state NOT IN ('unavailable', 'no_permission'))"
        all(
            """
            SELECT e.id, e.title, e.author, e.cover, ${knownSum("")},
                min(l.place_ms, coalesce(p.duration_ms, l.place_ms)) + ${knownSum("AND position < p.position")},
                min(c.furthest_ms, coalesce(u.duration_ms, c.furthest_ms)) + ${knownSum("AND position < u.position")}, p.position > 0 OR l.place_ms > 0 OR u.position > 0 OR c.furthest_ms > 0,
                c.finished_at, l.rate_percent, e.added_at, l.listened_at, (SELECT count(*) FROM track WHERE edition_id = e.id),
                ${filesIn("'new', 'ready'")}, ${filesIn("'changed'")}, ${filesIn("'damaged'")}, coalesce(o.value, '0'),
                e.uid, EXISTS (SELECT 1 FROM copy WHERE edition_id = e.id), e.partner_copy,
                (SELECT value FROM override WHERE edition_id = e.id AND field = 'linked')
            FROM edition e JOIN listening l ON l.edition_id = e.id JOIN cycle c ON c.edition_id = e.id AND c.id = l.cycle
                JOIN track p ON p.id = l.place_track JOIN track u ON u.id = c.furthest_track
                LEFT JOIN override o ON o.edition_id = e.id AND o.field = 'shelved'
            """,
        ) {
            val files = it.getLong(12)
            val ready = it.getLong(13)
            val partnerCopy = Copies.entries.firstOrNull { copies -> copies.name.lowercase() == it.getText(19) }
            val hasCopy = it.getBoolean(18)
            LibraryBook(
                it.getLong(0), it.getText(1), it.textOrNull(2), it.textOrNull(3), it.longOrNull(4), it.longOrNull(5), it.longOrNull(6),
                it.getLong(7) != 0L, !it.isNull(8), it.getText(16) == "1", it.getLong(9).toInt(), it.getLong(10), it.longOrNull(11),
                files.toInt(),
                when {
                    ready == files -> null
                    // Only on the other device, which is not a problem here.
                    !hasCopy && partnerCopy != null && partnerCopy != Copies.NONE -> null
                    it.getLong(14) > 0 -> BookProblem.CHANGED
                    ready == 0L && it.getLong(15) == 0L -> BookProblem.GONE
                    it.getLong(15) > 0 -> BookProblem.DAMAGED
                    else -> BookProblem.INCOMPLETE
                },
                it.textOrNull(17), hasCopy, partnerCopy, it.textOrNull(20),
            )
        }
    }

    suspend fun cover(hash: String): ByteArray? = read { one("SELECT jpeg FROM cover WHERE hash = ?", hash) { it.getBlob(0) } }

    /** Tracks without a [Track.uri], which [files] help to find. */
    suspend fun book(id: Long): Book? = read { readBook(id) }

    internal fun Session.readBook(id: Long): Book? {
        val tracks = all(
            """
            SELECT t.id, t.duration_ms, coalesce((SELECT f.path FROM copy_file cf JOIN file f ON f.id = cf.file_id
                WHERE cf.track_id = t.id ORDER BY f.state = 'missing', f.id LIMIT 1), '')
            FROM track t WHERE t.edition_id = ? ORDER BY t.position
            """, id,
        ) { Track(it.getLong(0), it.getText(2), it.longOrNull(1)) }
        val index = tracks.withIndex().associate { it.value.id to it.index }
        val chapters = all("SELECT title, track_id, offset_ms FROM chapter WHERE edition_id = ?", id) {
            ChapterStart(it.getText(0), TrackPosition(index.getValue(it.getLong(1)), it.getLong(2)))
        }.sortedBy { it.place }
        val listening = one(
            """
            SELECT l.place_track, l.place_ms, c.furthest_track, c.furthest_ms, l.interruption_track, l.interruption_ms, l.paused_at, l.cycle,
                c.finished_at, l.revision, l.spent, l.rate_percent, l.rate_revision
            FROM listening l JOIN cycle c ON c.edition_id = l.edition_id AND c.id = l.cycle WHERE l.edition_id = ?
            """, id,
        ) {
            fun place(column: Int) = it.longOrNull(column)?.let { track -> TrackPosition(index.getValue(track), it.getLong(column + 1)) }
            Listening(
                pausedAtMs = it.getLong(6), place = place(0)!!, furthest = place(2)!!, interruption = place(4), cycle = it.getText(7),
                finishedAtMs = it.longOrNull(8), revision = Json.decodeFromString(it.getText(9)), spent = it.getLong(10),
                ratePercent = it.getLong(11).toInt(), rateRevision = Json.decodeFromString(it.getText(12)),
            ).fitted(tracks.map { track -> track.durationMs })
        } ?: return null
        return one("SELECT title, author, narrator, cover FROM edition WHERE id = ?", id) {
            Book(id, it.getText(0), it.textOrNull(1), it.textOrNull(2), it.textOrNull(3), tracks, chapters, listening)
        }
    }

    /**
     * The best file for each track that this device may be able to open, a damaged one last. Another recording must not
     * play with the progress of this one, so a changed file waits for the user, and one of another size for its hash.
     */
    suspend fun files(id: Long): List<BookFile> = read {
        all(
            """
            SELECT cf.track_id, f.source_id, s.location, f.path, f.size FROM copy_file cf JOIN file f ON f.id = cf.file_id JOIN copy c ON c.id = cf.copy_id
                JOIN source s ON s.id = f.source_id JOIN track t ON t.id = cf.track_id
            WHERE cf.edition_id = ? AND f.state NOT IN ('missing', 'changed') AND (f.state = 'ready' OR f.size = t.size) AND s.state NOT IN ('unavailable', 'no_permission')
            ORDER BY f.state NOT IN ('ready', 'new'), c.preferred DESC, c.id
            """, id,
        ) { BookFile(it.getLong(0), it.getLong(1), it.getBlob(2).decodeToString(), it.getText(3), it.getLong(4)) }.distinctBy { it.trackId }
    }

    suspend fun trackFiles(id: Long): List<TrackFile> = read {
        all(
            """
            SELECT coalesce(f.path, ''), t.duration_ms, CASE WHEN f.id IS NULL OR s.state IN ('unavailable', 'no_permission') THEN 'missing' ELSE f.state END
            FROM track t LEFT JOIN file f ON f.id =
                (SELECT cf.file_id FROM copy_file cf JOIN file o ON o.id = cf.file_id JOIN source os ON os.id = o.source_id WHERE cf.track_id = t.id
                    ORDER BY os.state IN ('unavailable', 'no_permission'), o.state NOT IN ('ready', 'new'), o.id LIMIT 1)
                LEFT JOIN source s ON s.id = f.source_id
            WHERE t.edition_id = ? ORDER BY t.position
            """, id,
        ) { TrackFile(fileName(it.getText(0)), it.longOrNull(1), FileState.valueOf(it.getText(2).uppercase())) }
    }

    /** The folder that holds or held the files of the book. */
    suspend fun sourceOf(book: Long): Long? = read { one("SELECT source_id FROM copy WHERE edition_id = ? ORDER BY id", book) { it.getLong(0) } }

    // Listening

    /** Queued at once, so a pause is saved even when the caller ends right after it. Fails when the disk refuses. */
    fun save(book: Book, listening: Listening, history: List<HistoryEntry> = emptyList(), isPlaying: Boolean = false): Deferred<Unit> =
        savingLater { writeListening(book, listening, history, isPlaying) }

    /** For a book that is not in the player. */
    suspend fun change(id: Long, edit: (Listening) -> Listening) = saving {
        readBook(id)?.let { writeListening(it, edit(it.listening), emptyList(), isPlaying = false) }
    }

    /** `true` until the next start, when the book has become a copy of another one. */
    suspend fun isJoined(id: Long): Boolean = withContext(queue) { id in joined }

    /** What became of a merged book, for the saves that began before the player has learned about it. */
    private class Joined(val into: Long, val tracks: Map<Long, Long>, val cycles: MutableMap<String, String>) {
        var hasSaved = false
    }

    private val joined = mutableMapOf<Long, Joined>()

    /** The user still listens to the merged copy, so its place is the newest one. */
    private fun Session.writeJoined(book: Book, listening: Listening, history: List<HistoryEntry>, isPlaying: Boolean, joined: Joined) {
        val kept = readBook(joined.into) ?: throw BookGone()
        val tracks = book.tracks.map { it.copy(id = joined.tracks[it.id] ?: throw BookGone()) }
        val cycle = joined.cycles[listening.cycle] ?: listening.cycle
        // The user can have finished the other book since.
        val isFinished = one("SELECT 1 FROM cycle WHERE edition_id = ? AND id = ? AND finished_at IS NOT NULL", kept.id, cycle) { it.getLong(0) } != null
        if (isFinished && listening.finishedAtMs == null) joined.cycles[listening.cycle] = UUID.randomUUID().toString()
        val moved = listening.moved(tracks, kept.tracks)?.let { it.copy(cycle = joined.cycles[it.cycle] ?: it.cycle) } ?: throw BookGone()
        val isSameCycle = moved.cycle == kept.listening.cycle
        val next = kept.listening.replacedWith(
            if (isSameCycle) moved.copy(furthest = maxOf(moved.furthest, kept.listening.furthest)) else moved, installation,
        )
        val entries = history.mapNotNull { it.moved(tracks, kept.tracks) }.map { it.copy(cycle = joined.cycles[it.cycle] ?: it.cycle) }
        val replaced = kept.listening.takeIf { !joined.hasSaved && !it.isUntouched && it.place != moved.place }?.toHistory(now())
        joined.hasSaved = true
        writeListening(kept, next, listOfNotNull(replaced) + entries, isPlaying)
    }

    internal fun Session.writeListening(book: Book, listening: Listening, history: List<HistoryEntry>, isPlaying: Boolean) {
        if (one("SELECT 1 FROM edition WHERE id = ?", book.id) { it.getLong(0) } == null) {
            return writeJoined(book, listening, history, isPlaying, joined[book.id] ?: throw BookGone())
        }
        fun id(place: TrackPosition) = book.tracks[place.track].id
        val finished = one("SELECT finished_at FROM cycle WHERE edition_id = ? AND id = ?", book.id, listening.cycle) { it.longOrNull(0) ?: -1 }
        // While the cycle lasts, the current state goes to the other device by itself, without a number.
        val seq = if (finished == null || finished != (listening.finishedAtMs ?: -1)) nextSeq() else null
        run(
            """
            INSERT INTO cycle (edition_id, id, started_at, finished_at, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT DO UPDATE SET started_at = coalesce(started_at, excluded.started_at), finished_at = excluded.finished_at,
                furthest_track = excluded.furthest_track, furthest_ms = excluded.furthest_ms, seq = coalesce(?, seq)
            """,
            book.id, listening.cycle, if (isPlaying) now() else null, listening.finishedAtMs, id(listening.furthest),
            listening.furthest.offsetMs, seq ?: 0, seq,
        )
        run(
            """
            UPDATE listening SET cycle = ?, place_track = ?, place_ms = ?, interruption_track = ?, interruption_ms = ?, paused_at = ?,
                listened_at = coalesce(?, listened_at), revision = ?, spent = ?, rate_percent = ?, rate_revision = ? WHERE edition_id = ?
            """,
            listening.cycle, id(listening.place), listening.place.offsetMs, listening.interruption?.let(::id), listening.interruption?.offsetMs,
            listening.pausedAtMs, if (isPlaying) now() else null, Json.encodeToString(listening.revision), listening.spent,
            listening.ratePercent, Json.encodeToString(listening.rateRevision), book.id,
        )
        history.forEach { remember(book.id, it, ::id) }
        if (history.isNotEmpty()) run("DELETE FROM history WHERE at < ?", now() - HISTORY_MS)
    }

    internal fun Session.remember(book: Long, entry: HistoryEntry, id: (TrackPosition) -> Long) = run(
        "INSERT INTO history (id, edition_id, cycle, place_track, place_ms, furthest_track, furthest_ms, at, seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        UUID.randomUUID().toString(), book, entry.cycle, id(entry.place), entry.place.offsetMs, id(entry.furthest), entry.furthest.offsetMs,
        entry.atMs, nextSeq(),
    )

    /**
     * Both editions have the same files, paired in [tracks]. The later listening holds and the other place goes to the
     * history. Everything else that the user did in [from] moves to [into], because [from] is deleted after this.
     */
    internal fun Session.joinListening(from: Long, into: Long, tracks: Map<Long, Long>) {
        val lost = readBook(from) ?: return
        val kept = readBook(into) ?: return
        fun TrackPosition.moved() = copy(track = kept.tracks.indexOfFirst { it.id == tracks[lost.tracks[track].id] })
        fun listenedAt(id: Long) = one("SELECT listened_at FROM listening WHERE edition_id = ?", id) { it.longOrNull(0) }
        val lostWins = !lost.listening.isUntouched && (kept.listening.isUntouched || (listenedAt(from) ?: 0) > (listenedAt(into) ?: 0))

        class Cycle(val id: String, val startedAt: Long?, val finishedAt: Long?, val track: Long, val offsetMs: Long)
        fun cycles(edition: Long) = all("SELECT id, started_at, finished_at, furthest_track, furthest_ms FROM cycle WHERE edition_id = ?", edition) {
            Cycle(it.getText(0), it.longOrNull(1), it.longOrNull(2), it.getLong(3), it.getLong(4))
        }
        val present = cycles(into).associateBy { it.id }
        // The first cycle has the same name everywhere. Two of them become one unless either is finished, because a late
        // save of the other one would undo that.
        val names = cycles(from).associateTo(mutableMapOf()) { cycle ->
            val same = present[cycle.id]
            val isOpen = cycle.finishedAt == null && same?.finishedAt == null
            val joins = isOpen && (!lostWins || cycle.id != lost.listening.cycle || cycle.id == kept.listening.cycle)
            val name = if (same == null || joins) cycle.id else UUID.randomUUID().toString()
            if (name != same?.id && !lost.listening.isUntouched) {
                run(
                    "INSERT INTO cycle (edition_id, id, started_at, finished_at, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    into, name, cycle.startedAt, cycle.finishedAt, tracks.getValue(cycle.track), cycle.offsetMs, nextSeq(),
                )
            }
            cycle.id to name
        }
        all("SELECT id, cycle, place_track, furthest_track FROM history WHERE edition_id = ?", from) {
            listOf(it.getText(0), it.getText(1), tracks.getValue(it.getLong(2)), tracks.getValue(it.getLong(3)))
        }.forEach { (id, cycle, place, furthest) ->
            run(
                "UPDATE history SET edition_id = ?, cycle = ?, place_track = ?, furthest_track = ?, seq = ? WHERE id = ?",
                into, names[cycle] ?: cycle, place, furthest, nextSeq(), id,
            )
        }
        run("UPDATE OR IGNORE override SET edition_id = ?, seq = ? WHERE edition_id = ?", into, nextSeq(), from)
        joined[from] = Joined(into, tracks, names)
        if (lost.listening.isUntouched) return

        val cycle = names.getValue(lost.listening.cycle)
        val state = lost.listening.run { copy(cycle = cycle, place = place.moved(), furthest = furthest.moved(), interruption = interruption?.moved()) }
        if (!lostWins) {
            remember(into, state.toHistory(now())) { kept.tracks[it.track].id }
            val own = kept.listening
            if (cycle != own.cycle || state.furthest <= own.furthest) return
            return writeListening(kept, own.move(own.place, state.furthest, own.interruption, own.pausedAtMs, installation), emptyList(), isPlaying = false)
        }
        val furthest = if (cycle == kept.listening.cycle) maxOf(kept.listening.furthest, state.furthest) else state.furthest
        val history = if (kept.listening.isUntouched) emptyList() else listOf(kept.listening.toHistory(now()))
        writeListening(kept, kept.listening.replacedWith(state.copy(furthest = furthest), installation), history, isPlaying = false)
        run("UPDATE listening SET listened_at = coalesce(?, listened_at) WHERE edition_id = ?", listenedAt(from), into)
    }

    /** Newest first. */
    suspend fun history(book: Long): List<PastPlace> = read {
        val tracks = all("SELECT id FROM track WHERE edition_id = ? ORDER BY position", book) { it.getLong(0) }
        all(
            """
            SELECT h.id, h.cycle, h.place_track, h.place_ms, h.furthest_track, h.furthest_ms, h.at, h.undone, c.finished_at, c.furthest_track, c.furthest_ms
            FROM history h LEFT JOIN cycle c ON c.edition_id = h.edition_id AND c.id = h.cycle WHERE h.edition_id = ? AND h.at >= ? ORDER BY h.at DESC, h.seq DESC
            """, book, now() - HISTORY_MS,
        ) {
            fun place(column: Int) = TrackPosition(tracks.indexOf(it.getLong(column)), it.getLong(column + 1))
            PastPlace(
                it.getText(0), HistoryEntry(it.getText(1), place(2), place(4), it.getLong(6)), it.longOrNull(8), if (it.isNull(9)) null else place(9),
                it.getBoolean(7),
            )
        }
    }

    /** The place has been used by **Cofnij**. */
    suspend fun markUndone(entry: String) = write { run("UPDATE history SET undone = 1, seq = ? WHERE id = ? AND undone = 0", nextSeq(), entry) }

    /**
     * A book starts with the default speed. When it is not 1.0×, it counts as a choice made here, because two devices could
     * never settle different speeds without revisions.
     */
    internal fun Session.claimRates() =
        run("UPDATE listening SET rate_revision = ? WHERE rate_percent <> 100 AND rate_revision = '{}'", Json.encodeToString(Revision(mapOf(installation to 1L))))

    /**
     * At the next connection everything comes again. Every call goes below all numbers used before, so the end of a series
     * that is already on its way cannot cancel it.
     */
    internal fun Session.receiveAgain() = run("UPDATE received SET seq = min(seq, 0) - 1")

    /** Everything about the book goes to the other device again, for example under a new name. */
    internal fun Session.renumber(edition: Long) = listOf("edition" to "id", "override" to "edition_id", "chapter_edit" to "edition_id", "cycle" to "edition_id", "history" to "edition_id")
        .forEach { (table, column) -> run("UPDATE $table SET seq = ? WHERE $column = ?", nextSeq(), edition) }

    /** A book added again after its removal is newer than the removal. */
    internal fun Session.outlastRemoval(edition: Long, uid: String) {
        val removal = one("SELECT revision FROM removal WHERE uid = ?", uid) { Json.decodeFromString<Revision>(it.getText(0)) } ?: return
        val book = readBook(edition) ?: return
        writeListening(book, book.listening.outlasting(removal, installation), emptyList(), isPlaying = false)
        run("DELETE FROM removal WHERE uid = ?", uid)
    }

    /** The other device may know a merged book by its own name, and there it has to disappear too. */
    internal fun Session.leaveName(edition: Long) {
        val (uid, title, revision) = one("SELECT e.uid, e.title, l.revision FROM edition e JOIN listening l ON l.edition_id = e.id WHERE e.id = ?", edition) {
            Triple(it.textOrNull(0) ?: return@one null, it.getText(1), it.getText(2))
        } ?: return
        run("INSERT OR REPLACE INTO removal (uid, title, revision, removed_at, seq) VALUES (?, ?, ?, ?, ?)", uid, title, revision, now(), nextSeq())
    }

    /** **Odłóż książkę** and back. */
    suspend fun setShelved(book: Long, isShelved: Boolean) = override(book, "shelved", if (isShelved) "1" else null) { it == "1" }

    /** **Powiąż wydania** with another recording, or null to take it back. Places still never move between them (D-03). */
    suspend fun setLinked(book: Long, uid: String?) = override(book, "linked", uid) { it }

    private suspend fun override(book: Long, field: String, value: String?, meaning: (String?) -> Any?) = write {
        val old = one("SELECT value, revision FROM override WHERE edition_id = ? AND field = ?", book, field) {
            it.textOrNull(0) to Json.decodeFromString<Revision>(it.getText(1))
        }
        if (meaning(old?.first) == meaning(value)) return@write
        run(
            "INSERT OR REPLACE INTO override (edition_id, field, value, revision, seq) VALUES (?, ?, ?, ?, ?)",
            book, field, value, Json.encodeToString((old?.second ?: Revision()).raised()), nextSeq(),
        )
    }

    private fun Revision.raised() = setting(installation, this[installation] + 1)

    // Settings

    suspend fun settings(): PlaybackSettings = read { readSettings() }

    internal fun Session.readSettings(): PlaybackSettings {
        val default = PlaybackSettings()
        return PlaybackSettings(
            setting("skip_back_ms", Long.serializer()) ?: default.skipBackMs, setting("skip_forward_ms", Long.serializer()) ?: default.skipForwardMs,
            setting("default_rate_percent", Int.serializer()) ?: default.defaultRatePercent,
            setting("rewind", RewindRule.serializer()) ?: default.rewind,
        )
    }

    private fun <T : Any> Session.setting(name: String, type: KSerializer<T>): T? =
        one("SELECT value FROM setting WHERE name = ?", name) { Json.decodeFromString(type, it.getText(0)) }

    suspend fun save(settings: PlaybackSettings) = write {
        change("skip_back_ms", settings.skipBackMs, Long.serializer())
        change("skip_forward_ms", settings.skipForwardMs, Long.serializer())
        change("default_rate_percent", settings.defaultRatePercent, Int.serializer())
        change("rewind", settings.rewind, RewindRule.serializer())
    }

    private fun <T> Session.change(name: String, value: T, type: KSerializer<T>) {
        val text = Json { encodeDefaults = true }.encodeToString(type, value)
        val old = one("SELECT value, revision FROM setting WHERE name = ?", name) { it.getText(0) to Json.decodeFromString<Revision>(it.getText(1)) }
        if (old?.first == text) return
        run(
            "INSERT OR REPLACE INTO setting (name, value, revision, seq) VALUES (?, ?, ?, ?)",
            name, text, Json.encodeToString((old?.second ?: Revision()).raised()), nextSeq(),
        )
    }
}
