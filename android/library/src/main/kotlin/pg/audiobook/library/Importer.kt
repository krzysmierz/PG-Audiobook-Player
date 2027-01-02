package pg.audiobook.library

import android.os.Process
import java.io.FileInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileChannel.MapMode.READ_ONLY
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonPrimitive
import pg.audiobook.domain.ChapterSource
import pg.audiobook.domain.FIRST_CYCLE
import pg.audiobook.domain.FileChapter
import pg.audiobook.domain.FileInfo
import pg.audiobook.domain.FoundBook
import pg.audiobook.domain.ScannedFile
import pg.audiobook.domain.SplitRule
import pg.audiobook.domain.TagReader
import pg.audiobook.domain.Tags
import pg.audiobook.domain.chaptersOf
import pg.audiobook.domain.copyFingerprint
import pg.audiobook.domain.describeBook
import pg.audiobook.domain.editionUid
import pg.audiobook.domain.groupFiles
import pg.audiobook.domain.indexMp3
import pg.audiobook.domain.isCutMp4
import pg.audiobook.domain.folderOf
import pg.audiobook.domain.toHistory
import pg.audiobook.domain.undecidedFolders

private const val PARALLEL_READS = 4

enum class SourceKind { LIBRARY, BOOK }
enum class SourceState { READY, SCANNING, CANCELLED, UNAVAILABLE, NO_PERMISSION }
data class Source(val id: Long, val kind: SourceKind, val location: String, val name: String, val state: SourceState, val books: Int)

/** Files that wait for the user to say how to split them. */
data class Undecided(val sourceId: Long, val sourceName: String, val path: String, val files: Int, val folders: Int)

/** One book has turned out to be another copy of [into]. */
data class Merged(val from: Long, val into: Long)

/**
 * Finds books in the folders of the user. First the new files become books that can be played, then each file is read
 * whole for its hash and the exact MP3 length. Every step is saved, so an interrupted import goes on where it stopped.
 */
class Importer(
    private val library: Library, private val sources: SourceReader, private val tags: TagReader, private val unnamedChapter: (Int) -> String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val reader = Executors.newSingleThreadExecutor { work ->
        Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            work.run()
        }, "import")
    }.asCoroutineDispatcher()

    private val mergedBooks = MutableSharedFlow<Merged>(extraBufferCapacity = 16)
    val merged: SharedFlow<Merged> = mergedBooks

    // Sources

    suspend fun sources(): List<Source> = library.read {
        all(
            """
            SELECT id, kind, location, name, state, (SELECT count(DISTINCT edition_id) FROM copy WHERE source_id = source.id)
            FROM source ORDER BY id
            """,
        ) {
            Source(
                it.getLong(0), if (it.getText(1) == "book") SourceKind.BOOK else SourceKind.LIBRARY, it.getBlob(2).decodeToString(), it.getText(3),
                SourceState.valueOf(it.getText(4).uppercase()), it.getLong(5).toInt(),
            )
        }
    }

    /** The id of the present source when this folder is already in the library. */
    suspend fun addSource(kind: SourceKind, location: String, name: String): Long = library.write {
        one("SELECT id FROM source WHERE location = ?", location.encodeToByteArray()) { it.getLong(0) }
            ?: insert("INSERT INTO source (kind, location, name) VALUES (?, ?, ?)", kind.name.lowercase(), location.encodeToByteArray(), name)
    }

    /** The books stay, with their progress. */
    suspend fun removeSource(id: Long) = library.write { run("DELETE FROM source WHERE id = ?", id) }

    /** The files are recognized again by their paths and contents. */
    suspend fun moveSource(id: Long, location: String, name: String) =
        library.write { run("UPDATE source SET location = ?, name = ?, state = 'ready' WHERE id = ?", location.encodeToByteArray(), name, id) }

    suspend fun undecided(): List<Undecided> = library.read {
        val skipped = all("SELECT source_id, path FROM source_rule WHERE rule = 'skip'") { it.getLong(0) to it.getText(1) }.toSet()
        all(
            "SELECT f.source_id, s.name, f.path FROM file f JOIN source s ON s.id = f.source_id WHERE f.state = 'undecided'",
        ) { Triple(it.getLong(0), it.getText(1), it.getText(2)) }
            .groupBy({ it.first to it.second }, { it.third }).flatMap { (source, paths) ->
                undecidedFolders(paths).map { set ->
                    Undecided(source.first, source.second, set.path, set.files.size, set.files.distinctBy(::folderOf).size)
                }
            }.filter { (it.sourceId to it.path) !in skipped }
    }

    /** Takes effect with the next [refresh]. */
    suspend fun decide(undecided: Undecided, rule: SplitRule) = library.write {
        val name = Json.encodeToJsonElement(SplitRule.serializer(), rule).jsonPrimitive.content
        run("INSERT OR REPLACE INTO source_rule (source_id, path, rule) VALUES (?, ?, ?)", undecided.sourceId, undecided.path, name)
        if (rule == SplitRule.SKIP) return@write
        val inside = all("SELECT id, path FROM file WHERE source_id = ? AND state = 'undecided'", undecided.sourceId) { it.getLong(0) to it.getText(1) }
        inside.filter { (_, path) -> undecided.path.isEmpty() || path.startsWith(undecided.path + "/") }
            .forEach { (id) -> run("UPDATE file SET state = 'new' WHERE id = ?", id) }
    }

    // Import

    /** Only one at a time. Reports the number of read files and all files to read. */
    suspend fun refresh(sourceId: Long, onProgress: (Int, Int) -> Unit = { _, _ -> }) = withContext(reader) {
        val source = sources().firstOrNull { it.id == sourceId } ?: return@withContext
        setState(sourceId, SourceState.SCANNING)
        val end = try {
            val listing = sources.list(source.location)
            compare(sourceId, listing.audio)
            findRenamed(sourceId, listing, onProgress)
            findBooks(source, listing, onProgress)
            readFiles(source, listing, onProgress)
            SourceState.READY
        } catch (e: CancellationException) {
            withContext(NonCancellable) { setState(sourceId, SourceState.CANCELLED) }
            throw e
        } catch (e: SecurityException) {
            SourceState.NO_PERMISSION
        } catch (e: SourceUnavailable) {
            SourceState.UNAVAILABLE
        }
        library.write {
            run("UPDATE source SET state = ?, scanned_at = CASE WHEN ? THEN ? ELSE scanned_at END WHERE id = ?",
                end.name.lowercase(), end == SourceState.READY, now(), sourceId)
        }
    }

    private suspend fun setState(id: Long, state: SourceState) =
        library.write { run("UPDATE source SET state = ? WHERE id = ?", state.name.lowercase(), id) }

    /** Marks new and changed files to be read. A missing file stays known, because it can come back. */
    private suspend fun compare(sourceId: Long, listed: List<SourceFile>) = library.write {
        class Known(val id: Long, val size: Long, val modifiedMs: Long?, val state: String)

        val known = all("SELECT id, path, size, modified_at, state FROM file WHERE source_id = ?", sourceId) {
            it.getText(1) to Known(it.getLong(0), it.getLong(2), it.longOrNull(3), it.getText(4))
        }.toMap()
        listed.forEach { file ->
            val old = known[file.path]
            when {
                old == null ->
                    run("INSERT INTO file (source_id, path, size, modified_at) VALUES (?, ?, ?, ?)", sourceId, file.path, file.size, file.modifiedMs)
                old.size != file.size || old.modifiedMs != file.modifiedMs || old.state == "missing" ->
                    run("UPDATE file SET size = ?, modified_at = ?, state = 'new' WHERE id = ?", file.size, file.modifiedMs, old.id)
            }
        }
        val present = listed.mapTo(mutableSetOf()) { it.path }
        known.filterKeys { it !in present }.values.forEach { file ->
            run("DELETE FROM file WHERE id = ? AND id NOT IN (SELECT file_id FROM copy_file)", file.id)
            run("UPDATE file SET state = 'missing' WHERE id = ?", file.id)
        }
    }

    /**
     * A new file with the content of a missing one from the same folder is the same file, so its book keeps everything.
     * Different books can share a file, such as the introduction of a publisher, so that is not enough when nothing else
     * is left of the copy. Folders that moved are recognized later by all their files.
     */
    private suspend fun findRenamed(sourceId: Long, listing: Listing, onProgress: (Int, Int) -> Unit) {
        class Known(val id: Long, val path: String, val size: Long, val hash: String?, val copy: Long, val track: Long, val isMissing: Boolean)
        class Added(val id: Long, val path: String, val size: Long, val modifiedMs: Long?)

        val known = library.read {
            all(
                """
                SELECT f.id, f.path, f.size, CASE WHEN f.hash = t.hash THEN f.hash END, cf.copy_id, t.id, f.state = 'missing'
                FROM file f JOIN copy_file cf ON cf.file_id = f.id JOIN track t ON t.id = cf.track_id WHERE f.source_id = ? ORDER BY t.position
                """, sourceId,
            ) { Known(it.getLong(0), it.getText(1), it.getLong(2), it.textOrNull(3), it.getLong(4), it.getLong(5), it.getBoolean(6)) }
        }
        val missing = known.filter { it.isMissing && it.hash != null }
        if (missing.isEmpty()) return
        val places = missing.mapTo(mutableSetOf()) { folderOf(it.path) to it.size }
        val added = library.read {
            all(
                "SELECT id, path, size, modified_at FROM file WHERE source_id = ? AND state = 'new' AND id NOT IN (SELECT file_id FROM copy_file) ORDER BY path",
                sourceId,
            ) { Added(it.getLong(0), it.getText(1), it.getLong(2), it.longOrNull(3)) }
        }.filter { (folderOf(it.path) to it.size) in places }
        val uris = listing.audio.associate { it.path to it.uri }
        val found = mutableMapOf<Known, Added>()
        added.forEachIndexed { index, file ->
            onProgress(index, added.size)
            val hash = uris[file.path]?.let { hashOf(it) }
            missing.firstOrNull { it !in found && it.hash == hash && folderOf(it.path) == folderOf(file.path) }?.let { found[it] = file }
        }
        known.groupBy { it.copy }.values.forEach { copy ->
            if (copy.none { it in found } || copy.all { it.isMissing } && copy.any { it !in found }) return@forEach
            library.write {
                copy.forEach { old ->
                    val file = found[old] ?: return@forEach
                    run("DELETE FROM file WHERE id = ?", file.id)
                    run("UPDATE file SET path = ?, modified_at = ? WHERE id = ?", file.path, file.modifiedMs, old.id)
                    setState(old.id, old.track)
                }
            }
        }
    }

    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun hashOf(uri: String): String? = try {
        sources.open(uri).use { hash(it) }.toHexString()
    } catch (e: IOException) {
        null
    }

    /** [isTrusted] when what it says about itself belongs to its book, so it has not been replaced since. */
    private class Loose(val id: Long, val path: String, val edition: Long?, val isTrusted: Boolean)

    /** Files without a book become books. A file added to the folder of a present book joins it. */
    private suspend fun findBooks(source: Source, listing: Listing, onProgress: (Int, Int) -> Unit) {
        val files = library.read {
            all(
                """
                SELECT f.id, f.path, cf.edition_id, t.id IS NULL OR f.state = 'ready' OR f.state = 'new' AND f.hash IS NULL AND t.hash IS NULL AND f.size = t.size
                FROM file f LEFT JOIN copy_file cf ON cf.file_id = f.id LEFT JOIN track t ON t.id = cf.track_id
                WHERE f.source_id = ? AND f.state <> 'missing'
                """, source.id,
            ) { Loose(it.getLong(0), it.getText(1), it.longOrNull(2), it.getBoolean(3)) }
        }
        val hasNew = library.read {
            long("SELECT count(*) FROM file WHERE source_id = ? AND state = 'new' AND id NOT IN (SELECT file_id FROM copy_file)", source.id) > 0
        }
        if (!hasNew) return
        val loose = files.filter { it.edition == null }
        // Reading the tags can take long, and the user can stop only an import that shows itself.
        onProgress(0, loose.size)
        val folders = loose.mapTo(mutableSetOf()) { folderOf(it.path) }
        val neighbours = files.filter { it.edition != null && (source.kind == SourceKind.BOOK || isNear(it.path, folders)) }
        val uris = listing.audio.associate { it.path to it.uri }
        val read = readTags((loose + neighbours).mapNotNull { file -> uris[file.path]?.let { file.path to it } })
        val rules = library.read {
            all("SELECT path, rule FROM source_rule WHERE source_id = ?", source.id) {
                it.getText(0) to Json.decodeFromJsonElement(SplitRule.serializer(), JsonPrimitive(it.getText(1)))
            }
        }.toMap()
        val grouping = groupFiles(read.map { (path, info) -> ScannedFile(path, info?.tags ?: Tags()) }, rules, source.kind == SourceKind.BOOK)
        val byPath = files.associateBy { it.path }
        val waiting = grouping.undecided.flatMap { it.files }.toMutableList()
        grouping.books.forEach { found ->
            currentCoroutineContext().ensureActive()
            val inside = found.files.map(byPath::getValue)
            val owners = inside.mapNotNull { it.edition }.distinct()
            when {
                inside.none { it.edition == null } -> Unit
                owners.isEmpty() -> create(source, found, inside, read, listing, uris)
                owners.size == 1 && files.count { it.edition == owners.single() } == inside.count { it.edition != null } ->
                    extend(source, owners.single(), found, inside, read)
                else -> waiting += found.files
            }
        }
        // Files of a skipped folder wait too, or they would count as new every time.
        val placed = grouping.books.flatMapTo(mutableSetOf()) { it.files }
        waiting += loose.map { it.path }.filter { it !in placed }
        library.write {
            waiting.map(byPath::getValue).filter { it.edition == null }.forEach { run("UPDATE file SET state = 'undecided' WHERE id = ?", it.id) }
        }
    }

    /** In the same folder or on another disc of the same book. */
    private fun isNear(path: String, folders: Set<String>): Boolean {
        val folder = folderOf(path)
        return folder in folders || folders.any { it.isNotEmpty() && (folderOf(it) == folder || folder.isNotEmpty() && folderOf(folder) == folderOf(it)) }
    }

    private suspend fun readTags(files: List<Pair<String, String>>): Map<String, FileInfo?> = coroutineScope {
        files.chunked(PARALLEL_READS).flatMap { part ->
            currentCoroutineContext().ensureActive()
            part.map { (path, uri) -> async { path to tags.read(uri) } }.awaitAll()
        }.toMap()
    }

    private suspend fun create(
        source: Source, found: FoundBook, files: List<Loose>, read: Map<String, FileInfo?>, listing: Listing, uris: Map<String, String>,
    ) {
        val description = describeBook(found.name ?: source.name, found.files.map { read[it]?.tags ?: Tags() })
        val cover = findCover(found, listing, uris, description.title)
        library.write {
            cover?.let { run("INSERT OR IGNORE INTO cover (hash, jpeg) VALUES (?, ?)", it.hash, it.jpeg) }
            // SQLite gives the id of a merged edition to the next one, and a late save would land in another book.
            val edition = nextSeq()
            run(
                "INSERT INTO edition (id, added_at, title, author, narrator, language, year, cover, seq) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                edition, now(), description.title, description.author, description.narrator, description.language, description.year, cover?.hash, edition,
            )
            val copy = insert("INSERT INTO copy (edition_id, source_id, path) VALUES (?, ?, ?)", edition, source.id, found.path)
            val tracks = files.mapIndexed { position, file -> addTrack(edition, copy, position, file, read[file.path]?.durationMs) }
            run(
                "INSERT INTO cycle (edition_id, id, furthest_track, furthest_ms, seq) VALUES (?, ?, ?, 0, ?)", edition, FIRST_CYCLE, tracks.first(),
                nextSeq(),
            )
            run(
                "INSERT INTO listening (edition_id, place_track, place_ms, paused_at, rate_percent) VALUES (?, ?, 0, ?, ?)", edition, tracks.first(),
                now(), library.run { readSettings() }.defaultRatePercent,
            )
            library.run { claimRates() }
            saveChapters(edition, infos(tracks, files, read))
        }
    }

    private fun Session.addTrack(edition: Long, copy: Long, position: Int, file: Loose, durationMs: Long?): Long {
        val track = insert(
            "INSERT INTO track (edition_id, position, size, duration_ms, duration_source) SELECT ?, ?, size, ?, ? FROM file WHERE id = ?",
            edition, position, durationMs, durationMs?.let { "container" }, file.id,
        )
        run("INSERT INTO copy_file (file_id, edition_id, copy_id, track_id) VALUES (?, ?, ?, ?)", file.id, edition, copy, track)
        return track
    }

    private fun infos(tracks: List<Long>, files: List<Loose>, read: Map<String, FileInfo?>): Map<Long, FileInfo> =
        tracks.zip(files).filter { (_, file) -> file.isTrusted }.mapNotNull { (track, file) -> read[file.path]?.let { track to it } }.toMap()

    /** The files that are not in [read], also those missing now, keep their chapters. */
    private fun Session.saveChapters(edition: Long, read: Map<Long, FileInfo>) {
        val book = library.run { readBook(edition) } ?: return
        val sources = book.tracks.mapIndexed { index, track ->
            val info = read[track.id]
            val known = book.embeddedChapters.filter { it.place.track == index }.map { FileChapter(it.title, it.place.offsetMs) }
            ChapterSource(track.path, info?.tags ?: Tags(), info?.chapters ?: known)
        }
        val chapters = chaptersOf(sources, unnamedChapter)
        run("DELETE FROM chapter WHERE edition_id = ?", edition)
        chapters.forEachIndexed { index, chapter ->
            run(
                "INSERT INTO chapter (edition_id, key, title, track_id, offset_ms) VALUES (?, ?, ?, ?, ?)",
                edition, "f:$index", chapter.title, book.tracks[chapter.place.track].id, chapter.place.offsetMs,
            )
        }
    }

    /** The places stay with their files, whatever the new order. */
    private suspend fun extend(source: Source, edition: Long, found: FoundBook, files: List<Loose>, read: Map<String, FileInfo?>) = library.write {
        val copy = one(
            "SELECT cf.copy_id FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.edition_id = ? AND f.source_id = ?", edition, source.id,
        ) { it.getLong(0) }!!
        run("UPDATE copy SET path = ? WHERE id = ?", found.path, copy)
        run("UPDATE track SET position = -1 - position WHERE edition_id = ?", edition)
        val tracks = files.mapIndexed { position, file ->
            if (file.edition == null) return@mapIndexed addTrack(edition, copy, position, file, read[file.path]?.durationMs)
            val track = long("SELECT track_id FROM copy_file WHERE file_id = ?", file.id)
            run("UPDATE track SET position = ? WHERE id = ?", position, track)
            track
        }
        // Tracks whose files are missing now go last in their old order.
        all("SELECT id FROM track WHERE edition_id = ? AND position < 0 ORDER BY position DESC", edition) { it.getLong(0) }
            .forEachIndexed { index, track -> run("UPDATE track SET position = ? WHERE id = ?", files.size + index, track) }
        saveChapters(edition, infos(tracks, files, read))
        run("UPDATE edition SET fingerprint = NULL, seq = ? WHERE id = ?", nextSeq(), edition)
    }

    private suspend fun findCover(found: FoundBook, listing: Listing, uris: Map<String, String>, title: String): Cover? {
        val embedded = found.files.take(3).firstNotNullOfOrNull { path -> uris[path]?.let { tags.cover(it) }?.let(::shrinkCover) }
        return embedded ?: coverFile(listing.images, found.path, found.files, title)?.let { image ->
            try {
                shrinkCover(sources.open(image.uri).use { it.readBytes() })
            } catch (e: IOException) {
                null
            }
        }
    }

    // Contents

    /** [isReplaced] when another file has taken the place of the one that gave the known length and chapters. */
    private class Unread(
        val fileId: Long, val path: String, val edition: Long, val track: Long, val hasDuration: Boolean, val isReplaced: Boolean,
    )

    private suspend fun readFiles(source: Source, listing: Listing, onProgress: (Int, Int) -> Unit) {
        val unread = library.read {
            all(
                """
                SELECT f.id, f.path, cf.edition_id, cf.track_id, t.duration_ms IS NOT NULL, t.hash IS NULL AND (f.hash IS NOT NULL OR f.size <> t.size)
                FROM file f JOIN copy_file cf ON cf.file_id = f.id JOIN track t ON t.id = cf.track_id
                WHERE f.source_id = ? AND f.state = 'new' ORDER BY cf.edition_id, t.position
                """, source.id,
            ) { Unread(it.getLong(0), it.getText(1), it.getLong(2), it.getLong(3), it.getBoolean(4), it.getBoolean(5)) }
        }
        val listed = listing.audio.associateBy { it.path }
        onProgress(0, unread.size)
        unread.forEachIndexed { index, file ->
            currentCoroutineContext().ensureActive()
            val source = listed[file.path]
            val content = source?.let { readContent(it.uri, file) }
            val isLastOfBook = unread.getOrNull(index + 1)?.edition != file.edition
            // Changed since the listing, perhaps into another recording. The next import sees it with its new size. Zero is
            // also the size of a file whose provider does not tell it.
            val isOutdated = content != null && source.size > 0 && content.size != source.size
            identifying {
                if (!isOutdated && saveContent(file, content)) content?.info?.let { saveChapters(file.edition, mapOf(file.track to it)) }
                listOfNotNull(if (isLastOfBook) identify(file.edition) else null)
            }
            onProgress(index + 1, unread.size)
        }
        // An import interrupted between two files of a book leaves nothing unread but no identity either.
        identifying {
            all("SELECT DISTINCT e.id FROM edition e JOIN copy c ON c.edition_id = e.id WHERE e.fingerprint IS NULL AND c.source_id = ?", source.id) { it.getLong(0) }
                .mapNotNull { identify(it) }
        }
    }

    /** The player must hear about every merged book, also when the import is cancelled at that moment. */
    private suspend fun identifying(block: Session.() -> List<Merged>) =
        withContext(NonCancellable) { library.write(block).forEach { mergedBooks.emit(it) } }

    /** [info] only when the length or the chapters were not known. */
    private class Content(
        val hash: String, val size: Long, val durationMs: Long?, val durationSource: String?, val info: FileInfo?, val isCut: Boolean,
    )

    @OptIn(ExperimentalStdlibApi::class)
    private suspend fun readContent(uri: String, file: Unread): Content? = try {
        sources.open(uri).use { stream ->
            val hash = hash(stream)
            val channel = stream.channel
            val index = if (channel.size() > Int.MAX_VALUE) null else indexMp3(channel.map(READ_ONLY, 0, channel.size()))
            val isCut = index == null && isCutMp4(channel.size(), channel::readAt)
            val info = if (!isCut && (file.isReplaced || index == null && !file.hasDuration)) tags.read(uri) else null
            Content(
                hash.toHexString(), channel.size(), index?.durationMs ?: info?.durationMs,
                if (index != null) "mp3_frames" else info?.durationMs?.let { "container" }, info, isCut,
            )
        }
    } catch (e: SecurityException) {
        throw e
    } catch (e: IOException) {
        null
    }

    private suspend fun hash(stream: FileInputStream): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val size = stream.channel.size()
        var at = 0L
        while (at < size) {
            currentCoroutineContext().ensureActive()
            val part = minOf(size - at, HASHED_AT_ONCE)
            digest.update(stream.channel.map(READ_ONLY, at, part))
            at += part
        }
        return digest.digest()
    }

    /** `false` when the file is damaged or waits for the user. */
    private fun Session.saveContent(file: Unread, content: Content?): Boolean {
        fun isOfKnownSize() = long("SELECT t.size = f.size FROM track t JOIN file f ON f.id = ? WHERE t.id = ?", file.fileId, file.track) != 0L
        if (content == null || content.isCut) {
            // The length that it declares is not there.
            if (content != null && isOfKnownSize()) {
                run("UPDATE track SET duration_ms = NULL, duration_source = NULL WHERE id = ? AND hash IS NULL", file.track)
            }
            run("UPDATE file SET state = 'damaged' WHERE id = ?", file.fileId)
            return false
        }
        run("UPDATE file SET hash = ? WHERE id = ?", content.hash, file.fileId)
        // Without a hash the size is all that is known about the file that the user has listened to.
        val isUnknown = one("SELECT 1 FROM track WHERE id = ? AND hash IS NULL", file.track) { it.getLong(0) } != null
        if (isUnknown && !isOfKnownSize() && library.run { readBook(file.edition) }?.listening?.isUntouched == false) {
            run("UPDATE file SET state = 'changed' WHERE id = ?", file.fileId)
            return false
        }
        if (content.durationMs != null || file.isReplaced) {
            run(
                "UPDATE track SET duration_ms = ?, duration_source = ? WHERE id = ? AND (hash IS NULL OR hash = ?)",
                content.durationMs, content.durationSource, file.track, content.hash,
            )
        }
        run("UPDATE track SET hash = ?, size = (SELECT size FROM file WHERE id = ?) WHERE id = ? AND hash IS NULL", content.hash, file.fileId, file.track)
        setState(file.fileId, file.track)
        return one("SELECT 1 FROM file WHERE id = ? AND state = 'ready'", file.fileId) { it.getLong(0) } != null
    }

    private fun Session.setState(file: Long, track: Long) =
        run(
            """
            UPDATE file SET state = (SELECT CASE WHEN t.hash <> file.hash THEN 'changed' WHEN t.duration_ms IS NULL THEN 'damaged' ELSE 'ready' END
                FROM track t WHERE t.id = ?) WHERE id = ?
            """, track, file,
        )

    private fun Session.hashes(edition: Long) = all("SELECT hash FROM track WHERE edition_id = ? ORDER BY position", edition) { it.textOrNull(0) }

    /** Gives the edition its identity once all files are read. The same files under another edition are its copy. */
    private fun Session.identify(edition: Long): Merged? {
        val hashes = hashes(edition)
        val fingerprint = copyFingerprint(hashes) ?: return null
        val uid = one("SELECT uid FROM edition WHERE id = ?", edition) { it.textOrNull(0) }
        if (uid == null) {
            val computed = editionUid(hashes)
            val similar = all("SELECT id FROM edition WHERE id <> ? AND (uid = ? OR fingerprint = ?)", edition, computed, fingerprint) { it.getLong(0) }
            // The uid outlives a replaced file, so only the present files tell whether the recording is the same.
            similar.firstOrNull { editionUid(hashes(it)) == computed }?.let { return merge(edition, it) }
            // Another book can hold this name since its files were replaced.
            val free = generateSequence(computed!!) { editionUid(listOf(it)) }
                .first { name -> one("SELECT 1 FROM edition WHERE uid = ?", name) { it.getLong(0) } == null }
            run("UPDATE edition SET uid = ? WHERE id = ?", free, edition)
            library.run { outlastRemoval(edition, free) }
        } else {
            // The other device has had these files all along, and here they were not complete.
            one(
                "SELECT id FROM edition WHERE id <> ? AND fingerprint = ? AND NOT EXISTS (SELECT 1 FROM copy WHERE edition_id = edition.id)", edition, fingerprint,
            ) { it.getLong(0) }?.let { return merge(edition, it) }
        }
        // Until now both devices have left out what concerns these files.
        if (uid == null || one("SELECT fingerprint FROM edition WHERE id = ?", edition) { it.textOrNull(0) } != fingerprint) library.run {
            receiveAgain()
            renumber(edition)
        }
        run("UPDATE edition SET fingerprint = ?, seq = ? WHERE id = ?", fingerprint, nextSeq(), edition)
        return null
    }

    private fun Session.merge(from: Long, into: Long): Merged {
        fun tracks(edition: Long) = all("SELECT hash, id FROM track WHERE edition_id = ? ORDER BY position", edition) { it.getText(0) to it.getLong(1) }
        // The same file can be in a book twice, so every track gets its own pair.
        val free = tracks(into).groupBy({ it.first }, { it.second }).mapValues { ArrayDeque(it.value) }
        val pairs = tracks(from).associate { (hash, track) -> track to free.getValue(hash).removeFirst() }
        library.run { joinListening(from, into, pairs) }
        val copies = all("SELECT id, source_id, path FROM copy WHERE edition_id = ?", from) { Triple(it.getLong(0), it.getLong(1), it.getText(2)) }
        val files = all(
            "SELECT cf.copy_id, cf.file_id, cf.track_id, f.path FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.edition_id = ? ORDER BY cf.file_id", from,
        ) { CopiedFile(it.getLong(0), it.getLong(1), pairs.getValue(it.getLong(2)), it.getText(3)) }
        library.run { leaveName(from) }
        run("DELETE FROM edition WHERE id = ?", from)
        copies.forEach { (id, source, path) ->
            val inside = files.filter { it.copy == id }
            // Two copies can lie in one folder, but the path of a file belongs to one of them only.
            val isTaken = one("SELECT 1 FROM copy WHERE source_id = ? AND path = ? AND edition_id = ?", source, path, into) { it.getLong(0) } != null
            val copy = insert(
                "INSERT INTO copy (edition_id, source_id, path) VALUES (?, ?, ?)", into, source, if (isTaken) inside.firstOrNull()?.path ?: return@forEach else path,
            )
            inside.forEach { run("INSERT INTO copy_file (file_id, edition_id, copy_id, track_id) VALUES (?, ?, ?, ?)", it.file, into, copy, it.track) }
        }
        forgetMovedCopies(into)
        return Merged(from, into)
    }

    private class CopiedFile(val copy: Long, val file: Long, val track: Long, val path: String)

    /** After a folder was renamed, its old copy has no files left and only looks like a problem. */
    private fun Session.forgetMovedCopies(edition: Long) {
        val gone = all(
            """
            SELECT c.id FROM copy c WHERE c.edition_id = ?
                AND NOT EXISTS (SELECT 1 FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.copy_id = c.id AND f.state <> 'missing')
            """, edition,
        ) { it.getLong(0) }
        gone.forEach { copy ->
            run("DELETE FROM file WHERE id IN (SELECT file_id FROM copy_file WHERE copy_id = ?)", copy)
            run("DELETE FROM copy WHERE id = ?", copy)
        }
    }

    // Changed files

    /** The user confirmed that a changed file is the same recording. The place before that goes to the history. */
    suspend fun acceptChanged(edition: Long) = library.write {
        val book = library.run { readBook(edition) } ?: return@write
        library.run { remember(edition, book.listening.toHistory(now())) { book.tracks[it.track].id } }
        val changed = all(
            "SELECT cf.file_id, cf.track_id FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.edition_id = ? AND f.state = 'changed'", edition,
        ) { it.getLong(0) to it.getLong(1) }
        changed.forEach { (file, track) ->
            run("UPDATE track SET hash = NULL, size = (SELECT size FROM file WHERE id = ?), duration_ms = NULL, duration_source = NULL WHERE id = ?", file, track)
            run("UPDATE file SET state = 'new' WHERE id = ?", file)
        }
        run("UPDATE edition SET fingerprint = NULL WHERE id = ?", edition)
    }

    /** Reads the unreadable files of a book again with the next [refresh]. */
    suspend fun retryDamaged(edition: Long) = library.write {
        run("UPDATE file SET state = 'new' WHERE state = 'damaged' AND id IN (SELECT file_id FROM copy_file WHERE edition_id = ?)", edition)
    }

    /** The files are another recording. They become a book of their own and this one keeps its progress without them. */
    suspend fun separateChanged(edition: Long) = library.write {
        val copies = all(
            "SELECT DISTINCT cf.copy_id FROM copy_file cf JOIN file f ON f.id = cf.file_id WHERE cf.edition_id = ? AND f.state = 'changed'", edition,
        ) { it.getLong(0) }
        copies.forEach { copy ->
            run("UPDATE file SET state = 'new', hash = NULL WHERE id IN (SELECT file_id FROM copy_file WHERE copy_id = ?)", copy)
            run("DELETE FROM copy WHERE id = ?", copy)
        }
    }

    private companion object {
        const val HASHED_AT_ONCE = 64L * 1024 * 1024
    }
}

private fun FileChannel.readAt(offset: Long, count: Int): ByteArray {
    val buffer = ByteBuffer.allocate(count)
    while (buffer.hasRemaining()) if (read(buffer, offset + buffer.position()) < 0) break
    return buffer.array().copyOf(buffer.position())
}
