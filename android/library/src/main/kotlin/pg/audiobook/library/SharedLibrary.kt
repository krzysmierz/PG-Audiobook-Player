package pg.audiobook.library

import java.security.MessageDigest
import kotlinx.coroutines.Deferred
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import pg.audiobook.domain.Book
import pg.audiobook.domain.Conflict
import pg.audiobook.domain.Copies
import pg.audiobook.domain.FIRST_CYCLE
import pg.audiobook.domain.PastCycle
import pg.audiobook.domain.RecordChange
import pg.audiobook.domain.Revision
import pg.audiobook.domain.RewindRule
import pg.audiobook.domain.SharedChapter
import pg.audiobook.domain.SharedChapterEdit
import pg.audiobook.domain.SharedCycle
import pg.audiobook.domain.SharedEdition
import pg.audiobook.domain.SharedHistory
import pg.audiobook.domain.SharedOverride
import pg.audiobook.domain.SharedPart
import pg.audiobook.domain.SharedPlace
import pg.audiobook.domain.SharedRemoval
import pg.audiobook.domain.SharedSeries
import pg.audiobook.domain.SharedSetting
import pg.audiobook.domain.SharedTrack
import pg.audiobook.domain.Side
import pg.audiobook.domain.SyncChange
import pg.audiobook.domain.SyncResult
import pg.audiobook.domain.SyncedBook
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.copyFingerprint
import pg.audiobook.domain.removes
import pg.audiobook.domain.settleOrder
import pg.audiobook.domain.settleRecord

/** One message has to stay below 1 MB, also with its envelope. */
private const val PART_BYTES = 512_000
private const val RESULTS_MS = 7 * 24 * 3_600_000L
private const val HISTORY_MS = 90 * 24 * 3_600_000L

/** What the library shares with the other device. The rules are in `architektura/DANE.md`. */
class SharedLibrary(private val library: Library, private val side: Side, private val now: () -> Long = System::currentTimeMillis) {
    private val json = Json {
        encodeDefaults = true
        explicitNulls = false
    }

    // Books

    /** An edition without all hashes has no name that the other device could understand. */
    suspend fun find(uid: String): SyncedBook? = library.read { synced(uid)?.second }

    /** Together with the tracks that its places point to. */
    suspend fun opened(uid: String): Pair<Book, SyncedBook>? = library.read { synced(uid) }
    suspend fun uidOf(id: Long): String? = library.read { one("SELECT uid FROM edition WHERE id = ?", id) { it.textOrNull(0) } }
    suspend fun idOf(uid: String): Long? = library.read { idOf(uid) }

    /** Those that the user has touched, here or on the other device. */
    suspend fun touchedBooks(): List<SyncedBook> = library.read {
        all("SELECT e.uid FROM edition e JOIN listening l ON l.edition_id = e.id WHERE e.uid IS NOT NULL AND (l.revision <> '{}' OR l.rate_revision <> '{}')") {
            it.getText(0)
        }.mapNotNull { synced(it)?.second }
    }

    suspend fun openQuestions(): List<SyncedBook> = library.read {
        all("SELECT e.uid FROM edition e JOIN conflict c ON c.edition_id = e.id WHERE e.uid IS NOT NULL") { it.getText(0) }.mapNotNull { synced(it)?.second }
    }

    private fun Session.idOf(uid: String) = one("SELECT id FROM edition WHERE uid = ?", uid) { it.getLong(0) }

    private fun Session.hasCopy(edition: Long) = one("SELECT 1 FROM copy WHERE edition_id = ?", edition) { it.getLong(0) } != null

    private fun Session.hashes(edition: Long) = all("SELECT hash FROM track WHERE edition_id = ? ORDER BY position", edition) { it.textOrNull(0) }

    private fun Session.synced(uid: String): Pair<Book, SyncedBook>? {
        val id = idOf(uid) ?: return null
        val book = library.run { readBook(id) } ?: return null
        val conflict = one("SELECT question, proposal FROM conflict WHERE edition_id = ?", id) {
            Conflict(it.textOrNull(0), it.textOrNull(1)?.let(json::decodeFromString))
        }
        val copy = one("SELECT fingerprint FROM edition WHERE id = ?", id) { it.textOrNull(0) }
        val tracks = book.tracks.withIndex().associate { (index, track) -> track.id to index }
        val cycles = all("SELECT id, furthest_track, furthest_ms, finished_at FROM cycle WHERE edition_id = ? AND id <> ?", id, book.listening.cycle) {
            it.getText(0) to PastCycle(TrackPosition(tracks.getValue(it.getLong(1)), it.getLong(2)), it.longOrNull(3))
        }.toMap()
        return book to SyncedBook(uid, copy, hashes(id).map { it.orEmpty() }, book.durationsMs, hasCopy(id), book.listening, conflict = conflict, cycles = cycles)
    }

    /** Reads, decides and saves as one step. Null from [edit] changes nothing. */
    suspend fun change(uid: String, edit: (SyncedBook) -> SyncChange?) = library.saving {
        val (book, synced) = synced(uid) ?: return@saving
        edit(synced)?.let { save(book, it, isPlaying = false) }
    }

    /** For the book in the player, which knows its newest listening. Queued at once, in the order of the other saves. */
    fun saveOpen(book: Book, change: SyncChange, isPlaying: Boolean): Deferred<Unit> =
        library.savingLater { save(book, change, isPlaying) }

    private fun Session.save(book: Book, change: SyncChange, isPlaying: Boolean) {
        // The end of the previous cycle can have come before this change, when nothing could take it yet.
        val cycle = one("SELECT cycle FROM listening WHERE edition_id = ?", book.id) { it.getText(0) }
        if (cycle != change.listening.cycle) library.run { receiveAgain() }
        library.run { writeListening(book, change.listening, change.history, isPlaying) }
        val conflict = change.conflict?.takeIf { it.question != null || it.proposal != null }
        if (conflict == null) run("DELETE FROM conflict WHERE edition_id = ?", book.id)
        else run("INSERT OR REPLACE INTO conflict (edition_id, question, proposal) VALUES (?, ?, ?)", book.id, conflict.question, conflict.proposal?.let(json::encodeToString))
        change.outcome?.let { (command, result) -> keep(command, result) }
    }

    // Results of commands

    suspend fun outcome(command: String): SyncResult? =
        library.read { one("SELECT body FROM outcome WHERE id = ? AND kind = 'sync'", command) { json.decodeFromString<SyncResult>(it.getText(0)) } }

    suspend fun saveOutcome(command: String, result: SyncResult) = library.saving { keep(command, result) }

    private fun Session.keep(command: String, result: SyncResult) {
        run("DELETE FROM outcome WHERE at < ?", now() - RESULTS_MS)
        run("INSERT OR REPLACE INTO outcome (id, kind, at, body) VALUES (?, 'sync', ?, ?)", command, now(), json.encodeToString(result))
    }

    /** Open questions belong to the pair. A book without files here still tells where they were. */
    suspend fun forgetPartner() = library.write {
        run("DELETE FROM conflict")
        run("UPDATE edition SET partner_copy = 'unknown' WHERE id IN (SELECT edition_id FROM copy)")
    }

    // Sending

    suspend fun received(): Map<String, Long> = library.read { all("SELECT installation, seq FROM received") { it.getText(0) to it.getLong(1) }.toMap() }

    suspend fun copies(): Map<String, Copies> = library.read {
        all(
            """
            SELECT e.uid, (SELECT count(*) FROM track WHERE edition_id = e.id) = (SELECT count(DISTINCT cf.track_id) FROM copy_file cf
                JOIN file f ON f.id = cf.file_id JOIN source s ON s.id = f.source_id
                WHERE cf.edition_id = e.id AND f.state IN ('new', 'ready') AND s.state NOT IN ('unavailable', 'no_permission'))
            FROM edition e WHERE e.uid IS NOT NULL AND EXISTS (SELECT 1 FROM copy WHERE edition_id = e.id)
            """,
        ) { it.getText(0) to if (it.getBoolean(1)) Copies.COMPLETE else Copies.PARTIAL }.toMap()
    }

    /** All changes after [seq]. The last part is always there, because its number ends the series. */
    suspend fun changedSince(seq: Long): SharedSeries = library.read {
        class Shared(val id: Long, val uid: String, val hashes: List<String?>)

        val known = mutableMapOf<Long, Shared?>()
        fun edition(id: Long) = known.getOrPut(id) {
            one("SELECT uid FROM edition WHERE id = ? AND fingerprint IS NOT NULL", id) { it.textOrNull(0) }?.let { Shared(id, it, hashes(id)) }
        }
        fun place(edition: Shared, track: Long, offsetMs: Long): SharedPlace {
            val position = long("SELECT position FROM track WHERE id = ?", track)
            val index = long("SELECT count(*) FROM track WHERE edition_id = ? AND position < ?", edition.id, position).toInt()
            return SharedPlace(index, edition.hashes[index]!!, offsetMs)
        }
        val parts = mutableListOf(SharedPart())
        var size = 0
        fun <T> add(record: T, type: KSerializer<T>, into: SharedPart.(T) -> SharedPart) {
            val bytes = json.encodeToString(type, record).encodeToByteArray().size + 1
            if (size + bytes > PART_BYTES && size > 0) {
                parts += SharedPart()
                size = 0
            }
            size += bytes
            parts[parts.lastIndex] = parts.last().into(record)
        }

        all("SELECT id FROM edition WHERE seq > ? ORDER BY seq", seq) { it.getLong(0) }.mapNotNull(::edition).forEach { found ->
            val tracks = all("SELECT hash, size, duration_ms, duration_source FROM track WHERE edition_id = ? ORDER BY position", found.id) {
                SharedTrack(it.getText(0), it.getLong(1), it.longOrNull(2), it.textOrNull(3))
            }
            val chapters = all("SELECT key, title, track_id, offset_ms FROM chapter WHERE edition_id = ?", found.id) {
                Triple(it.getText(0), it.getText(1), it.getLong(2) to it.getLong(3))
            }.map { (key, title, at) -> SharedChapter(key, title, place(found, at.first, at.second)) }
            val record = one(
                """
                SELECT e.tracks_revision, e.added_at, e.title, e.author, e.narrator, e.language, e.year, e.series, e.series_hundredths, e.cover, l.revision
                FROM edition e JOIN listening l ON l.edition_id = e.id WHERE e.id = ?
                """, found.id,
            ) {
                SharedEdition(
                    found.uid, tracks, json.decodeFromString(it.getText(0)), it.getLong(1), it.getText(2), it.textOrNull(3), it.textOrNull(4), it.textOrNull(5),
                    it.longOrNull(6)?.toInt(), it.textOrNull(7), it.longOrNull(8)?.toInt(), it.textOrNull(9), chapters, hasCopy(found.id),
                    json.decodeFromString(it.getText(10)),
                )
            }
            if (record != null) add(record, SharedEdition.serializer()) { copy(editions = editions + it) }
        }
        all("SELECT edition_id, field, value, revision FROM override WHERE seq > ? ORDER BY seq", seq) {
            edition(it.getLong(0))?.let { found -> SharedOverride(found.uid, it.getText(1), it.textOrNull(2), json.decodeFromString(it.getText(3))) }
        }.filterNotNull().forEach { record -> add(record, SharedOverride.serializer()) { copy(overrides = overrides + it) } }
        all("SELECT edition_id, key, title, track_id, offset_ms, deleted, revision FROM chapter_edit WHERE seq > ? ORDER BY seq", seq) {
            edition(it.getLong(0))?.let { found ->
                SharedChapterEdit(
                    found.uid, it.getText(1), it.getText(2), place(found, it.getLong(3), it.getLong(4)), it.getBoolean(5), json.decodeFromString(it.getText(6)),
                )
            }
        }.filterNotNull().forEach { record -> add(record, SharedChapterEdit.serializer()) { copy(chapters = chapters + it) } }
        // The current cycle goes with the state of the book.
        all(
            """
            SELECT c.edition_id, c.id, c.started_at, c.finished_at, c.furthest_track, c.furthest_ms FROM cycle c JOIN listening l ON l.edition_id = c.edition_id
            WHERE c.id <> l.cycle AND c.seq > ? ORDER BY c.seq
            """, seq,
        ) {
            edition(it.getLong(0))?.let { found ->
                SharedCycle(found.uid, it.getText(1), it.longOrNull(2), it.longOrNull(3), place(found, it.getLong(4), it.getLong(5)))
            }
        }.filterNotNull().forEach { record -> add(record, SharedCycle.serializer()) { copy(cycles = cycles + it) } }
        all("SELECT edition_id, id, cycle, place_track, place_ms, furthest_track, furthest_ms, at, undone FROM history WHERE seq > ? ORDER BY seq", seq) {
            edition(it.getLong(0))?.let { found ->
                SharedHistory(
                    found.uid, it.getText(1), it.getText(2), place(found, it.getLong(3), it.getLong(4)), place(found, it.getLong(5), it.getLong(6)), it.getLong(7),
                    it.getBoolean(8),
                )
            }
        }.filterNotNull().forEach { record -> add(record, SharedHistory.serializer()) { copy(history = history + it) } }
        all("SELECT name, value, revision FROM setting WHERE seq > ?", seq) { SharedSetting(it.getText(0), it.getText(1), json.decodeFromString(it.getText(2))) }
            .forEach { record -> add(record, SharedSetting.serializer()) { copy(settings = settings + it) } }
        all("SELECT uid, title, revision, removed_at FROM removal WHERE seq > ?", seq) {
            SharedRemoval(it.getText(0), it.getText(1), json.decodeFromString(it.getText(2)), it.getLong(3))
        }.forEach { record -> add(record, SharedRemoval.serializer()) { copy(removals = removals + it) } }

        val last = long("SELECT seq FROM meta")
        parts[parts.lastIndex] = parts.last().copy(since = seq, seq = last)
        SharedSeries(parts, last)
    }

    // Receiving

    suspend fun missingCovers(part: SharedPart): List<String> = library.read { part.covers.filterNot { hasCover(it) } }

    private fun Session.hasCover(hash: String) = one("SELECT 1 FROM cover WHERE hash = ?", hash) { it.getLong(0) } != null

    suspend fun cover(hash: String): ByteArray? = library.cover(hash)

    /** Leaves out a picture other than the promised one. */
    @OptIn(ExperimentalStdlibApi::class)
    suspend fun saveCover(hash: String, jpeg: ByteArray) {
        if (jpeg.size > MAX_COVER_BYTES || MessageDigest.getInstance("SHA-256").digest(jpeg).toHexString() != hash) return
        library.saving { run("INSERT OR IGNORE INTO cover (hash, jpeg) VALUES (?, ?)", hash, jpeg) }
    }

    /** Books that stay here against a removal. Their listening has to outlast it before [apply]. */
    suspend fun refused(part: SharedPart): List<SharedRemoval> = library.read {
        part.removals.filter { removal ->
            val id = idOf(removal.uid) ?: return@filter false
            val own = revision(id)
            !removes(removal.revision, own, hasCopy(id)) && own.comparedTo(removal.revision) != Revision.Order.NEWER
        }
    }

    private fun Session.revision(edition: Long): Revision =
        one("SELECT revision FROM listening WHERE edition_id = ?", edition) { json.decodeFromString<Revision>(it.getText(0)) } ?: Revision()

    /** Saves the whole part together with the number that came with it. */
    suspend fun apply(part: SharedPart, from: String) = library.write {
        run("INSERT OR IGNORE INTO received (installation, seq) VALUES (?, 0)", from)
        part.editions.forEach { take(it) }
        part.overrides.forEach { take(it) }
        part.chapters.forEach { take(it) }
        part.cycles.forEach { take(it) }
        part.settings.forEach { take(it) }
        // Before the history, because entries of a merged book here can come back under the name of the other one.
        val known = if (part.removals.isEmpty()) emptyMap() else all("SELECT id, undone FROM history") { it.getText(0) to it.getBoolean(1) }.toMap()
        part.removals.forEach { take(it) }
        part.history.forEach { take(it, known[it.id] == true) }
        // The entries of a removed book could have come in an earlier part, when they still belonged to it.
        if (known.keys.any { one("SELECT 1 FROM history WHERE id = ?", it) { row -> row.getLong(0) } == null }) library.run { receiveAgain() }
        if (part.areCopiesComplete) run("UPDATE edition SET partner_copy = 'none'")
        part.copies.forEach { (uid, copies) -> run("UPDATE edition SET partner_copy = ? WHERE uid = ?", copies.name.lowercase(), uid) }
        // Not for a series that began before [receiveAgain], because it lacks what has to come again.
        part.seq?.let { run("UPDATE received SET seq = ? WHERE installation = ? AND seq >= ?", it, from, part.since) }
    }

    private fun Session.take(theirs: SharedEdition) {
        val removal = one("SELECT revision FROM removal WHERE uid = ?", theirs.uid) { json.decodeFromString<Revision>(it.getText(0)) }
        if (removal != null) {
            // Sent before the other device has learned about the removal.
            if (removes(removal, theirs.listening, hasCopy = false)) return
            run("DELETE FROM removal WHERE uid = ?", theirs.uid)
        }
        val copy = copyFingerprint(theirs.tracks.map { it.hash })
        if (side == Side.MAC) giveName(theirs.uid, copy)
        val id = idOf(theirs.uid) ?: one("SELECT id FROM edition WHERE fingerprint = ?", copy) { it.getLong(0) }?.also {
            // The same files under two names. The name from the phone holds, so the phone waits for the Mac to take it.
            if (side == Side.PHONE) return
            rename(it, theirs.uid)
        } ?: return insert(theirs)
        val isOwn = hasCopy(id)
        val before = editionRow(id)
        if (isOwn) {
            takeOrder(id, theirs)
            if (theirs.cover != null && hasCover(theirs.cover!!)) run("UPDATE edition SET cover = coalesce(cover, ?) WHERE id = ?", theirs.cover, id)
            if (one("SELECT 1 FROM chapter WHERE edition_id = ?", id) { it.getLong(0) } == null) replaceChapters(id, theirs.chapters)
        } else if (theirs.hasCopy) {
            run(
                """
                UPDATE edition SET title = ?, author = ?, narrator = ?, language = ?, year = ?, series = ?, series_hundredths = ?, cover = ?,
                    tracks_revision = ? WHERE id = ?
                """,
                theirs.title, theirs.author, theirs.narrator, theirs.language, theirs.year, theirs.series, theirs.seriesHundredths,
                theirs.cover?.takeIf { hasCover(it) }, json.encodeToString(theirs.tracksRevision), id,
            )
            replaceTracks(id, theirs.tracks)
            replaceChapters(id, theirs.chapters)
        }
        if (editionRow(id) != before) run("UPDATE edition SET seq = ? WHERE id = ?", nextSeq(), id)
    }

    /** Everything that the other device learns from a [SharedEdition]. */
    private fun Session.editionRow(id: Long) = listOf(
        all("SELECT title, author, narrator, language, year, series, series_hundredths, cover, tracks_revision, fingerprint FROM edition WHERE id = ?", id) { row ->
            List(10) { row.textOrNull(it) }
        },
        all("SELECT position, hash, size, duration_ms, duration_source FROM track WHERE edition_id = ? ORDER BY position", id) { row -> List(5) { row.textOrNull(it) } },
        all("SELECT key, title, track_id, offset_ms FROM chapter WHERE edition_id = ? ORDER BY key", id) { row -> List(4) { row.textOrNull(it) } },
    )

    private fun Session.insert(theirs: SharedEdition) {
        val id = nextSeq()
        run(
            """
            INSERT INTO edition (id, uid, fingerprint, tracks_revision, added_at, title, author, narrator, language, year, series, series_hundredths, cover, seq)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            id, theirs.uid, copyFingerprint(theirs.tracks.map { it.hash }), json.encodeToString(theirs.tracksRevision), theirs.addedAtMs, theirs.title,
            theirs.author, theirs.narrator, theirs.language, theirs.year, theirs.series, theirs.seriesHundredths, theirs.cover?.takeIf { hasCover(it) }, id,
        )
        val tracks = theirs.tracks.mapIndexed { position, track -> insertTrack(id, position, track) }
        run("INSERT INTO cycle (edition_id, id, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, 0, ?)", id, FIRST_CYCLE, tracks.first(), nextSeq())
        run("INSERT INTO listening (edition_id, place_track, place_ms, paused_at) VALUES (?, ?, 0, ?)", id, tracks.first(), now())
        replaceChapters(id, theirs.chapters)
    }

    private fun Session.insertTrack(edition: Long, position: Int, track: SharedTrack) = insert(
        "INSERT INTO track (edition_id, position, hash, size, duration_ms, duration_source) VALUES (?, ?, ?, ?, ?, ?)",
        edition, position, track.hash, track.size, track.durationMs, track.durationSource,
    )

    /** The old name must not come back as another book without files. */
    private fun Session.rename(edition: Long, uid: String) {
        library.run { leaveName(edition) }
        run("UPDATE edition SET uid = ? WHERE id = ?", uid, edition)
        library.run { renumber(edition) }
    }

    /**
     * Two books here, and the one with another set of files holds the name that the phone uses for the files of the second.
     * They exchange their names, because only the same files can share a place (D-03).
     */
    private fun Session.giveName(uid: String, copy: String?) {
        val holder = one("SELECT id FROM edition WHERE uid = ? AND fingerprint IS NOT ?", uid, copy) { it.getLong(0) }?.takeIf { hasCopy(it) } ?: return
        val (same, name) = one("SELECT id, uid FROM edition WHERE fingerprint = ? AND uid IS NOT NULL", copy) { it.getLong(0) to it.getText(1) } ?: return
        if (!hasCopy(same)) return
        run("UPDATE edition SET uid = NULL WHERE id = ?", holder)
        run("UPDATE edition SET uid = ? WHERE id = ?", uid, same)
        run("UPDATE edition SET uid = ? WHERE id = ?", name, holder)
        library.run {
            renumber(holder)
            renumber(same)
            receiveAgain()
        }
    }

    private fun Session.leave(uid: String, title: String, revision: Revision) = run(
        "INSERT OR REPLACE INTO removal (uid, title, revision, removed_at, seq) VALUES (?, ?, ?, ?, ?)",
        uid, title, json.encodeToString(revision), now(), nextSeq(),
    )

    private fun Session.takeOrder(edition: Long, theirs: SharedEdition) {
        val mine = all("SELECT hash, id FROM track WHERE edition_id = ? ORDER BY position", edition) { it.textOrNull(0) to it.getLong(1) }
        val own = one("SELECT tracks_revision FROM edition WHERE id = ?", edition) { json.decodeFromString<Revision>(it.getText(0)) }!!
        val hashes = theirs.tracks.map { it.hash }
        val settled = settleOrder(mine.map { it.first }, own, hashes, theirs.tracksRevision, side, library.installation) ?: return
        if (settled.change == RecordChange.TAKE && hashes != mine.map { it.first }) {
            val free = mine.groupBy({ it.first }, { it.second }).mapValues { ArrayDeque(it.value) }
            reorder(edition, hashes.map { free.getValue(it).removeFirst() })
            run("UPDATE edition SET fingerprint = ? WHERE id = ?", copyFingerprint(hashes), edition)
        }
        run("UPDATE edition SET tracks_revision = ? WHERE id = ?", json.encodeToString(settled.revision), edition)
    }

    private fun Session.reorder(edition: Long, tracks: List<Long>) {
        run("UPDATE track SET position = -1 - position WHERE edition_id = ?", edition)
        tracks.forEachIndexed { position, track -> run("UPDATE track SET position = ? WHERE id = ?", position, track) }
    }

    /** The files of a book that only the other device has. A replaced file keeps its place in the book, as it does there. */
    private fun Session.replaceTracks(edition: Long, theirs: List<SharedTrack>) {
        val mine = all("SELECT hash, id FROM track WHERE edition_id = ? ORDER BY position", edition) { it.textOrNull(0) to it.getLong(1) }
        val free = mine.groupBy({ it.first }, { it.second }).mapValues { ArrayDeque(it.value) }
        val kept = theirs.map { free[it.hash]?.removeFirstOrNull() }
        val spare = ArrayDeque(mine.map { it.second }.filter { it !in kept })
        run("UPDATE track SET position = -1 - position WHERE edition_id = ?", edition)
        val tracks = theirs.mapIndexed { position, track ->
            val id = kept[position] ?: spare.removeFirstOrNull() ?: return@mapIndexed insertTrack(edition, position, track)
            run(
                "UPDATE track SET position = ?, hash = ?, size = ?, duration_ms = ?, duration_source = ? WHERE id = ?",
                position, track.hash, track.size, track.durationMs, track.durationSource, id,
            )
            id
        }
        spare.forEach { gone ->
            run("DELETE FROM chapter WHERE track_id = ?", gone)
            run("DELETE FROM chapter_edit WHERE track_id = ?", gone)
            run("DELETE FROM history WHERE place_track = ? OR furthest_track = ?", gone, gone)
            run("UPDATE cycle SET furthest_track = ?, furthest_ms = 0 WHERE furthest_track = ?", tracks.last(), gone)
            run("UPDATE listening SET place_track = ?, place_ms = 0 WHERE place_track = ?", tracks.last(), gone)
            run("UPDATE listening SET interruption_track = NULL, interruption_ms = NULL WHERE interruption_track = ?", gone)
            run("DELETE FROM track WHERE id = ?", gone)
        }
        run("UPDATE edition SET fingerprint = ? WHERE id = ?", copyFingerprint(theirs.map { it.hash }), edition)
    }

    private fun Session.replaceChapters(edition: Long, chapters: List<SharedChapter>) {
        run("DELETE FROM chapter WHERE edition_id = ?", edition)
        chapters.forEach { chapter ->
            val track = track(edition, chapter.place) ?: return@forEach
            run(
                "INSERT OR REPLACE INTO chapter (edition_id, key, title, track_id, offset_ms) VALUES (?, ?, ?, ?, ?)",
                edition, chapter.key, chapter.title, track, chapter.place.offsetMs,
            )
        }
    }

    private fun Session.track(edition: Long, place: SharedPlace): Long? {
        val tracks = all("SELECT hash, id FROM track WHERE edition_id = ? ORDER BY position", edition) { it.textOrNull(0) to it.getLong(1) }
        return place.trackIn(tracks.map { it.first })?.let { tracks[it].second }
    }

    private fun Session.take(theirs: SharedOverride) {
        val id = idOf(theirs.uid) ?: return
        val mine = one("SELECT revision FROM override WHERE edition_id = ? AND field = ?", id, theirs.field) { json.decodeFromString<Revision>(it.getText(0)) }
        val settled = settleRecord(mine, theirs.revision, side, library.installation)
        if (settled.change == RecordChange.KEEP) return
        run(
            "INSERT OR REPLACE INTO override (edition_id, field, value, revision, seq) VALUES (?, ?, ?, ?, ?)",
            id, theirs.field, theirs.value, json.encodeToString(settled.revision), nextSeq(),
        )
    }

    private fun Session.take(theirs: SharedChapterEdit) {
        val id = idOf(theirs.uid) ?: return
        val mine = one("SELECT revision, deleted FROM chapter_edit WHERE edition_id = ? AND key = ?", id, theirs.key) {
            json.decodeFromString<Revision>(it.getText(0)) to it.getBoolean(1)
        }
        val settled = settleRecord(mine?.first, theirs.revision, side, library.installation, mine?.second == true, theirs.isDeleted)
        when (settled.change) {
            RecordChange.KEEP -> Unit
            RecordChange.JOIN -> run(
                "UPDATE chapter_edit SET revision = ?, seq = ? WHERE edition_id = ? AND key = ?", json.encodeToString(settled.revision), nextSeq(), id, theirs.key,
            )
            RecordChange.TAKE -> run(
                "INSERT OR REPLACE INTO chapter_edit (edition_id, key, title, track_id, offset_ms, deleted, revision, seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                id, theirs.key, theirs.title, track(id, theirs.place) ?: return, theirs.place.offsetMs, theirs.isDeleted, json.encodeToString(settled.revision), nextSeq(),
            )
        }
    }

    /** The current cycle follows the state of the book, which knows whose change is newer. */
    private fun Session.take(theirs: SharedCycle) {
        val id = idOf(theirs.uid) ?: return
        val track = track(id, theirs.furthest) ?: return
        if (one("SELECT 1 FROM listening WHERE edition_id = ? AND cycle = ?", id, theirs.id) { it.getLong(0) } != null) return
        class Mine(val startedAt: Long?, val finishedAt: Long?, val position: Long, val offsetMs: Long)
        val mine = one(
            "SELECT c.started_at, c.finished_at, t.position, c.furthest_ms FROM cycle c JOIN track t ON t.id = c.furthest_track WHERE c.edition_id = ? AND c.id = ?",
            id, theirs.id,
        ) { Mine(it.longOrNull(0), it.longOrNull(1), it.getLong(2), it.getLong(3)) }
        if (mine == null) {
            run(
                "INSERT INTO cycle (edition_id, id, started_at, finished_at, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, ?, ?, ?, ?)",
                id, theirs.id, theirs.startedAtMs, theirs.finishedAtMs, track, theirs.furthest.offsetMs, nextSeq(),
            )
            return
        }
        val position = long("SELECT position FROM track WHERE id = ?", track)
        val isFurther = compareValuesBy(position to theirs.furthest.offsetMs, mine.position to mine.offsetMs, { it.first }, { it.second }) > 0
        val startedAt = mine.startedAt ?: theirs.startedAtMs
        val finishedAt = mine.finishedAt ?: theirs.finishedAtMs
        if (!isFurther && startedAt == mine.startedAt && finishedAt == mine.finishedAt) return
        run("UPDATE cycle SET started_at = ?, finished_at = ?, seq = ? WHERE edition_id = ? AND id = ?", startedAt, finishedAt, nextSeq(), id, theirs.id)
        if (isFurther) run("UPDATE cycle SET furthest_track = ?, furthest_ms = ? WHERE edition_id = ? AND id = ?", track, theirs.furthest.offsetMs, id, theirs.id)
    }

    private fun Session.take(theirs: SharedHistory, wasUndone: Boolean) {
        val id = idOf(theirs.uid) ?: return
        val mine = one("SELECT undone FROM history WHERE id = ?", theirs.id) { it.getBoolean(0) }
        if (mine != null) {
            // It stays with its book here, also when the other device has merged that book into another one.
            if (theirs.isUndone && !mine) run("UPDATE history SET undone = 1, seq = ? WHERE id = ?", nextSeq(), theirs.id)
            return
        }
        if (theirs.atMs < now() - HISTORY_MS) return
        run(
            "INSERT INTO history (id, edition_id, cycle, place_track, place_ms, furthest_track, furthest_ms, at, undone, seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            theirs.id, id, theirs.cycle, track(id, theirs.place) ?: return, theirs.place.offsetMs, track(id, theirs.furthest) ?: return, theirs.furthest.offsetMs,
            theirs.atMs, theirs.isUndone || wasUndone, nextSeq(),
        )
    }

    private fun Session.take(theirs: SharedSetting) {
        val value = ownForm(theirs) ?: return
        val mine = one("SELECT revision FROM setting WHERE name = ?", theirs.name) { json.decodeFromString<Revision>(it.getText(0)) }
        val settled = settleRecord(mine, theirs.revision, side, library.installation)
        if (settled.change == RecordChange.KEEP) return
        run("INSERT OR REPLACE INTO setting (name, value, revision, seq) VALUES (?, ?, ?, ?)", theirs.name, value, json.encodeToString(settled.revision), nextSeq())
    }

    /** Null for a value that this app cannot use. The other device can write the same JSON in another order. */
    private fun ownForm(setting: SharedSetting): String? = try {
        when (setting.name) {
            "skip_back_ms", "skip_forward_ms" -> json.decodeFromString(Long.serializer(), setting.value).takeIf { it in 1_000..600_000 }?.toString()
            "default_rate_percent" -> json.decodeFromString(Int.serializer(), setting.value).takeIf { it in 50..300 && it % 5 == 0 }?.toString()
            "rewind" -> json.decodeFromString<RewindRule>(setting.value).takeIf { rule ->
                listOf(rule.short, rule.medium, rule.long).all { it.afterMs in 0..DAY_MS && it.backMs in 0..DAY_MS }
            }?.let(json::encodeToString)
            else -> null
        }
    } catch (_: SerializationException) {
        null
    }

    private fun Session.take(theirs: SharedRemoval) {
        val id = idOf(theirs.uid)
        if (id != null) {
            // It stays, and its newer listening brings it back to the other device, which has deleted everything about it.
            if (!removes(theirs.revision, revision(id), hasCopy(id))) return library.run { renumber(id) }
            run("DELETE FROM edition WHERE id = ?", id)
        }
        val mine = one("SELECT revision FROM removal WHERE uid = ?", theirs.uid) { json.decodeFromString<Revision>(it.getText(0)) }
        if (mine == null || mine.comparedTo(theirs.revision) != Revision.Order.EQUAL) {
            leave(theirs.uid, theirs.title, mine?.joinedWith(theirs.revision) ?: theirs.revision)
        }
    }

    // History and removal by the user

    /** **Usuń dane książki**. `false` when either device of the pair has its files. */
    suspend fun remove(id: Long, isPaired: Boolean): Boolean = library.write {
        val row = one("SELECT uid, title, partner_copy FROM edition WHERE id = ?", id) { Triple(it.textOrNull(0), it.getText(1), it.getText(2)) }
        if (row == null || hasCopy(id) || isPaired && (row.third == "partial" || row.third == "complete")) return@write false
        row.first?.let { uid -> leave(uid, row.second, library.run { readBook(id) }!!.listening.touch(library.installation).revision) }
        run("DELETE FROM edition WHERE id = ?", id)
        true
    }

    private companion object {
        const val MAX_COVER_BYTES = 500_000
        const val DAY_MS = 24 * 3_600_000L
    }
}
