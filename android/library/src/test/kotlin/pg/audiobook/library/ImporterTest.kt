package pg.audiobook.library

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pg.audiobook.domain.Book
import pg.audiobook.domain.ChapterStart
import pg.audiobook.domain.FileChapter
import pg.audiobook.domain.FileInfo
import pg.audiobook.domain.Listening
import pg.audiobook.domain.PlaybackSettings
import pg.audiobook.domain.Revision
import pg.audiobook.domain.SplitRule
import pg.audiobook.domain.TagReader
import pg.audiobook.domain.Tags
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.toHistory

/** 1 s of an MP3 is 38.28 frames. The letter makes the content of every file different. */
private const val FRAMES = 100
private const val DURATION_MS = 2_612L

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImporterTest {
    @get:Rule
    val temporary = TemporaryFolder()
    private val root by lazy { temporary.newFolder("audio") }
    private val tags = mutableMapOf<String, FileInfo>()
    private var isAvailable = true
    private var openedFiles = 0
    private var clock = 1_000L

    private val files = object : SourceReader {
        override fun list(location: String): Listing {
            if (!isAvailable) throw SourceUnavailable()
            val base = File(location)
            val all = base.walkTopDown().filter { it.isFile }.map { SourceFile(it.relativeTo(base).path, it.path, it.length(), it.lastModified()) }.toList()
            return Listing(all.filter { it.path.endsWith(".mp3") || it.path.endsWith(".m4b") }, emptyList())
        }

        override fun find(location: String, paths: Collection<String>) = paths.associateWith { path ->
            File(location, path).let { SourceFile(path, it.path, it.length(), it.lastModified()) }
        }.filterValues { File(it.uri).exists() }

        override fun open(uri: String) = FileInputStream(uri).also { openedFiles++ }
    }
    private val readTags = mutableListOf<String>()
    private val reader = object : TagReader {
        override suspend fun read(uri: String): FileInfo {
            readTags += File(uri).name
            return tags[File(uri).name] ?: FileInfo(Tags(), emptyList(), null)
        }

        override suspend fun cover(uri: String): ByteArray? = null
    }
    private val library by lazy { Library(Database(temporary.newFolder("db"), BundledSQLiteDriver()) { clock++ }) { clock++ } }
    private val importer by lazy { Importer(library, files, reader, { "Rozdział $it" }) { clock++ } }

    @BeforeTest
    fun open() = runBlocking { library.open() }

    @AfterTest
    fun close() = runBlocking { library.close() }

    private fun mp3(path: String, content: Char, frames: Int = FRAMES) = root.resolve(path).apply {
        parentFile!!.mkdirs()
        val frame = ByteArray(417) { content.code.toByte() }
        byteArrayOf(0xFF.toByte(), 0xFB.toByte(), 0x90.toByte(), 0).copyInto(frame)
        writeBytes(ByteArray(417 * frames) { frame[it % 417] })
    }

    private fun source(kind: SourceKind = SourceKind.LIBRARY, folder: File = root) = runBlocking { importer.addSource(kind, folder.path, folder.name) }
    private fun refresh(id: Long) = runBlocking { importer.refresh(id) }
    private fun books() = runBlocking { library.books() }
    /** The first reports of an import come before its books. */
    private fun hasBook(title: String) = books().any { it.title == title }
    private fun book(title: String) = runBlocking { library.book(books().single { it.title == title }.id)!! }
    private fun playable(title: String) = runBlocking { files.locate(library.files(books().single { it.title == title }.id)) }.values.map { File(it).name }
    private fun query(sql: String) = runBlocking { library.read { all(sql) { it.textOrNull(0) } } }

    private fun listen(title: String, place: TrackPosition) = book(title).let {
        runBlocking { library.save(it, it.listening.move(place, place, null, clock, library.installation), isPlaying = true).await() }
    }

    @Test
    fun `a folder becomes a book with exact lengths and an identity`() {
        mp3("Lalka/02.mp3", 'b')
        mp3("Lalka/01.mp3", 'a')
        refresh(source())
        val book = book("Lalka")
        assertEquals(listOf("Lalka/01.mp3", "Lalka/02.mp3"), book.tracks.map { it.path })
        assertEquals(listOf(DURATION_MS, DURATION_MS), book.durationsMs)
        assertEquals(listOf("01", "02"), book.chapters.map { it.title })
        assertNotNull(query("SELECT uid FROM edition").single())
        assertNotNull(query("SELECT fingerprint FROM edition").single())
        assertNull(books().single().problem)
    }

    @Test
    fun `an unchanged folder is not read again`() {
        mp3("Lalka/01.mp3", 'a')
        val id = source()
        refresh(id)
        val before = openedFiles
        refresh(id)
        assertEquals(before, openedFiles)
        assertEquals(1, books().size)
    }

    @Test
    fun `an interrupted import goes on without duplicates`() {
        repeat(3) { mp3("Lalka/0$it.mp3", 'a' + it) }
        val id = source()
        assertFailsWith<CancellationException> {
            runBlocking { importer.refresh(id) { done, _ -> if (done == 1) throw CancellationException() } }
        }
        assertEquals(SourceState.CANCELLED, runBlocking { importer.sources() }.single().state)
        assertNull(book("Lalka").lengthMs)
        refresh(id)
        assertEquals(3 * DURATION_MS, book("Lalka").lengthMs)
        assertEquals(1, books().size)
        assertEquals(3, openedFiles)
    }

    @Test
    fun `a file copied later joins its book and the place stays in the same file`() {
        mp3("Lalka/02.mp3", 'b')
        mp3("Lalka/03.mp3", 'c')
        val id = source()
        refresh(id)
        listen("Lalka", TrackPosition(0, 500))
        val uid = query("SELECT uid FROM edition")
        mp3("Lalka/01.mp3", 'a')
        refresh(id)
        val book = book("Lalka")
        assertEquals(listOf("01", "02", "03"), book.chapters.map { it.title })
        assertEquals(TrackPosition(1, 500), book.listening.place)
        assertEquals(uid, query("SELECT uid FROM edition"))
    }

    @Test
    fun `a renamed folder keeps the progress`() {
        mp3("Lalka/01.mp3", 'a')
        mp3("Lalka/02.mp3", 'b')
        val id = source()
        refresh(id)
        listen("Lalka", TrackPosition(1, 700))
        root.resolve("Lalka").renameTo(root.resolve("Lalka Prus"))
        refresh(id)
        val book = book("Lalka")
        assertEquals(TrackPosition(1, 700), book.listening.place)
        assertEquals("Lalka Prus/01.mp3", book.tracks.first().path)
        assertNull(books().single().problem)
        assertEquals(2, query("SELECT id FROM file").size)
    }

    @Test
    fun `renamed files keep their book and progress`() {
        listOf("1" to 'a', "2" to 'b', "3" to 'c').forEach { (name, content) -> mp3("Lalka/$name.mp3", content) }
        mp3("Solo/stary.mp3", 'd')
        val id = source()
        refresh(id)
        listen("Lalka", TrackPosition(1, 700))
        listen("Solo", TrackPosition(0, 300))
        root.resolve("Lalka/2.mp3").renameTo(root.resolve("Lalka/02.mp3"))
        root.resolve("Solo/stary.mp3").renameTo(root.resolve("Solo/nowy.mp3"))
        refresh(id)
        assertEquals(listOf("Lalka", "Solo"), books().map { it.title }.sorted())
        assertEquals(listOf(null, null), books().map { it.problem })
        assertEquals(listOf("Lalka/1.mp3", "Lalka/02.mp3", "Lalka/3.mp3"), book("Lalka").tracks.map { it.path })
        assertEquals(TrackPosition(1, 700), book("Lalka").listening.place)
        assertEquals("Solo/nowy.mp3" to TrackPosition(0, 300), book("Solo").let { it.tracks.single().path to it.listening.place })
    }

    @Test
    fun `a file shared by two recordings does not join them`() {
        mp3("Tom/01.mp3", 'w')
        mp3("Tom/02.mp3", 'a')
        val id = source()
        refresh(id)
        listen("Tom", TrackPosition(1, 700))
        root.resolve("Tom").deleteRecursively()
        mp3("Drugi/01.mp3", 'w')
        mp3("Drugi/02.mp3", 'b')
        refresh(id)
        assertEquals(BookProblem.GONE to null, books().associate { it.title to it.problem }.let { it["Tom"] to it["Drugi"] })
        assertEquals(TrackPosition(0, 0), book("Drugi").listening.place)

        // The same in one folder, with other names.
        root.resolve("Drugi").deleteRecursively()
        mp3("Tom/1 wstęp.mp3", 'w')
        mp3("Tom/2 tekst.mp3", 'c')
        refresh(id)
        assertEquals(3, books().size)
        assertEquals(2, query("SELECT id FROM track WHERE edition_id = (SELECT min(id) FROM edition)").size)
    }

    @Test
    fun `listening between a merge and its news goes to the merged book`() {
        mp3("A/01.mp3", 'a')
        mp3("A/02.mp3", 'b')
        val id = source()
        refresh(id)
        listen("A", TrackPosition(1, 300))
        mp3("B/01.mp3", 'b')
        mp3("B/02.mp3", 'a')
        var open: pg.audiobook.domain.Book? = null
        runBlocking { importer.refresh(id) { _, _ -> if (hasBook("B")) open = open ?: book("B") } }
        val late = open!!
        val place = TrackPosition(1, 800)
        runBlocking { library.save(late, late.listening.move(place, place, null, clock, library.installation), isPlaying = true).await() }
        // B has these files in the other order.
        assertEquals(TrackPosition(0, 800) to TrackPosition(1, 300), book("A").listening.let { it.place to it.furthest })
        assertEquals(listOf("300"), query("SELECT place_ms FROM history"))
    }

    @Test
    fun `the furthest place of an older copy is kept`() {
        mp3("A/01.mp3", 'a')
        mp3("A/02.mp3", 'b')
        val id = source()
        refresh(id)
        mp3("B/01.mp3", 'a')
        mp3("B/02.mp3", 'b')
        var isDone = false
        runBlocking {
            importer.refresh(id) { _, _ ->
                if (!isDone && hasBook("B")) {
                    listen("B", TrackPosition(1, 900))
                    listen("A", TrackPosition(0, 500))
                    isDone = true
                }
            }
        }
        assertEquals(TrackPosition(0, 500) to TrackPosition(1, 900), book("A").listening.let { it.place to it.furthest })
    }

    @Test
    fun `two equal files in one folder are copies of one book`() {
        mp3("X/Lalka.mp3", 'a')
        mp3("X/Inna.mp3", 'a')
        val id = source()
        refresh(id)
        runBlocking { importer.decide(importer.undecided().single(), SplitRule.BOOK_PER_FILE) }
        refresh(id)
        assertNull(books().single().problem)
        assertEquals(2, query("SELECT id FROM copy").size)

        runBlocking { importer.removeSource(id) }
        source().let {
            runBlocking { importer.decide(Undecided(it, "", "X", 2, 1), SplitRule.BOOK_PER_FILE) }
            refresh(it)
        }
        assertEquals(1, books().size)
    }

    @Test
    fun `only the present files decide whether a book is a copy`() {
        mp3("Lalka/01.mp3", 'a')
        mp3("Lalka/02.mp3", 'b')
        val id = source()
        refresh(id)
        mp3("Lalka/02.mp3", 'x', FRAMES * 2)
        refresh(id)
        runBlocking { importer.acceptChanged(books().single().id) }
        refresh(id)
        mp3("Dawna/01.mp3", 'a')
        mp3("Dawna/02.mp3", 'b')
        mp3("Kopia/01.mp3", 'a')
        mp3("Kopia/02.mp3", 'x', FRAMES * 2)
        refresh(id)
        assertEquals(listOf("Dawna", "Lalka"), books().map { it.title }.sorted())
        assertEquals(3, query("SELECT id FROM copy").size)
    }

    @Test
    fun `a joined copy brings its finished cycle, history and the place in a repeated file`() {
        fun copy(folder: String) = listOf('a', 'b', 'a').forEachIndexed { index, content -> mp3("$folder/0$index.mp3", content) }
        copy("A")
        val id = source()
        refresh(id)
        listen("A", TrackPosition(1, 400))
        copy("B")
        var isDone = false
        runBlocking {
            importer.refresh(id) { _, _ ->
                if (isDone || !hasBook("B")) return@refresh
                isDone = true
                val book = book("B")
                val me = library.installation
                val end = TrackPosition(2, 2_000)
                val finished = book.listening.move(end, end, null, clock, me).finish(me, 5_000)
                val again = finished.startCycle("drugi", me, clock).move(TrackPosition(2, 900), TrackPosition(2, 900), null, clock, me)
                runBlocking {
                    library.save(book, finished, isPlaying = true).await()
                    library.save(book, again, listOf(finished.toHistory(clock)), isPlaying = true).await()
                }
            }
        }
        val listening = book("A").listening
        assertEquals("drugi" to TrackPosition(2, 900), listening.cycle to listening.place)
        assertEquals(listOf("5000"), query("SELECT finished_at FROM cycle WHERE finished_at IS NOT NULL"))
        assertEquals(3, query("SELECT id FROM cycle").size)
        assertEquals(listOf("400", "2000"), query("SELECT place_ms FROM history ORDER BY place_ms"))
    }

    @Test
    fun `the same files in another order and folder are one edition`() {
        mp3("A/01.mp3", 'a')
        mp3("A/02.mp3", 'b')
        val id = source()
        refresh(id)
        listen("A", TrackPosition(1, 300))
        mp3("B/01.mp3", 'b')
        mp3("B/02.mp3", 'a')
        refresh(id)
        assertEquals(listOf("A"), books().map { it.title })
        assertEquals(2, query("SELECT id FROM copy").size)
        assertEquals(TrackPosition(1, 300), book("A").listening.place)
    }

    @Test
    fun `listening to the new copy before it is recognized is not lost`() {
        mp3("A/01.mp3", 'a')
        mp3("A/02.mp3", 'b')
        val id = source()
        refresh(id)
        listen("A", TrackPosition(0, 400))
        mp3("B/01.mp3", 'b')
        mp3("B/02.mp3", 'a')
        var listened = false
        runBlocking {
            importer.refresh(id) { _, _ ->
                if (listened || !hasBook("B")) return@refresh
                listen("B", TrackPosition(0, 900))
                listened = true
            }
        }
        val book = book("A")
        assertEquals(TrackPosition(1, 900), book.listening.place)
        assertEquals(listOf("400"), query("SELECT place_ms FROM history"))
    }

    @Test
    fun `a missing folder keeps the books and coming back restores them`() {
        mp3("Lalka/01.mp3", 'a')
        val id = source()
        refresh(id)
        listen("Lalka", TrackPosition(0, 400))
        isAvailable = false
        refresh(id)
        assertEquals(BookProblem.GONE, books().single().problem)
        assertEquals(emptyList(), runBlocking { library.files(books().single().id) })
        isAvailable = true
        refresh(id)
        assertNull(books().single().problem)
        assertEquals(TrackPosition(0, 400), book("Lalka").listening.place)
    }

    @Test
    fun `removing the source keeps the progress and adding it again finds the book`() {
        mp3("Lalka/01.mp3", 'a')
        refresh(source())
        listen("Lalka", TrackPosition(0, 400))
        runBlocking { importer.removeSource(importer.sources().single().id) }
        assertEquals(BookProblem.GONE, books().single().problem)
        refresh(source())
        assertNull(books().single().problem)
        assertEquals(TrackPosition(0, 400), book("Lalka").listening.place)
    }

    @Test
    fun `a changed file waits for the user`() {
        mp3("Lalka/01.mp3", 'a')
        mp3("Lalka/02.mp3", 'b')
        val id = source()
        refresh(id)
        listen("Lalka", TrackPosition(1, 400))
        mp3("Lalka/02.mp3", 'x', FRAMES * 2)
        refresh(id)
        assertEquals(BookProblem.CHANGED, books().single().problem)
        assertEquals(2 * DURATION_MS, book("Lalka").lengthMs)
        // Another recording must not play with this progress.
        assertEquals(listOf("Lalka/01.mp3"), runBlocking { library.files(books().single().id) }.map { it.path })

        runBlocking { importer.acceptChanged(books().single().id) }
        refresh(id)
        assertNull(books().single().problem)
        assertEquals(DURATION_MS + 5_224, book("Lalka").lengthMs)
        assertEquals(TrackPosition(1, 400), book("Lalka").listening.place)
        assertEquals(listOf("400"), query("SELECT place_ms FROM history"))
    }

    @Test
    fun `another recording under the old name becomes a new book`() {
        mp3("Lalka/01.mp3", 'a')
        val id = source()
        refresh(id)
        listen("Lalka", TrackPosition(0, 400))
        mp3("Lalka/01.mp3", 'x', FRAMES * 2)
        refresh(id)
        runBlocking { importer.separateChanged(books().single().id) }
        refresh(id)
        val (old, new) = books().sortedBy { it.addedAtMs }
        assertEquals(BookProblem.GONE to 400L, old.problem to old.placeMs)
        assertEquals(null to 0L, new.problem to new.placeMs)
    }

    @Test
    fun `uncertain files wait until the user decides`() {
        mp3("X/Lalka.mp3", 'a')
        mp3("X/Faraon.mp3", 'b')
        val id = source()
        refresh(id)
        assertEquals(0, books().size)
        val undecided = runBlocking { importer.undecided() }.single()
        assertEquals("X" to 2, undecided.path to undecided.files)
        runBlocking { importer.decide(undecided, SplitRule.BOOK_PER_FILE) }
        refresh(id)
        assertEquals(listOf("Faraon", "Lalka"), books().map { it.title }.sorted())
        assertTrue(runBlocking { importer.undecided() }.isEmpty())
    }

    @Test
    fun `skipped files stay out`() {
        mp3("X/Lalka.mp3", 'a')
        mp3("X/Faraon.mp3", 'b')
        val id = source()
        refresh(id)
        runBlocking { importer.decide(importer.undecided().single(), SplitRule.SKIP) }
        mp3("Y/01.mp3", 'c')
        refresh(id)
        assertEquals(listOf("Y"), books().map { it.title })
        assertTrue(runBlocking { importer.undecided() }.isEmpty())
    }

    @Test
    fun `an unreadable file is marked and the rest of the book works`() {
        mp3("Lalka/01.mp3", 'a')
        mp3("Lalka/02.mp3", 'b').writeText("to nie jest dźwięk")
        val id = source()
        refresh(id)
        assertEquals(BookProblem.DAMAGED, books().single().problem)
        assertEquals(listOf(DURATION_MS, null), book("Lalka").durationsMs)
        tags["02.mp3"] = FileInfo(Tags(), emptyList(), 5_000)
        runBlocking { importer.retryDamaged(books().single().id) }
        refresh(id)
        assertNull(books().single().problem)
    }

    @Test
    fun `tags describe the book and embedded chapters are kept`() {
        mp3("plik.m4b", 'a').writeText("ftyp")
        tags["plik.m4b"] = FileInfo(
            Tags(title = "Solaris", author = "Stanisław Lem", narrator = "Jan Nowak"), listOf(FileChapter("Przybysz", 0), FileChapter(null, 60_000)), 120_000,
        )
        refresh(source())
        val book = book("Solaris")
        assertEquals("Stanisław Lem" to "Jan Nowak", book.author to book.narrator)
        assertEquals(listOf("Przybysz" to 0L, "Rozdział 2" to 60_000L), book.chapters.map { it.title to it.place.offsetMs })
        assertEquals(120_000, book.lengthMs)
    }

    @Test
    fun `the whole state of listening survives a restart`() {
        repeat(3) { mp3("Lalka/0$it.mp3", 'a' + it) }
        refresh(source())
        val book = book("Lalka")
        val me = library.installation
        val next = book.listening.move(TrackPosition(1, 100), TrackPosition(2, 50), TrackPosition(1, 900), 5_000, me).withRate(125, me).finish(me, 6_000)
        runBlocking { library.save(book, next, listOf(pg.audiobook.domain.HistoryEntry("1", TrackPosition(2, 5), TrackPosition(2, 50), clock))).await() }
        assertEquals(next, book("Lalka").listening)
        val row = books().single()
        assertEquals(listOf<Any?>(DURATION_MS + 100, 2 * DURATION_MS + 50, true, true, 125), listOf(row.placeMs, row.furthestMs, row.isStarted, row.isFinished, row.ratePercent))

        val again = next.startCycle("drugi", me, 7_000)
        runBlocking { library.save(book, again).await() }
        assertEquals(again, book("Lalka").listening)
        assertEquals(listOf("6000", null), query("SELECT finished_at FROM cycle ORDER BY id"))
    }

    @Test
    fun `a failed save leaves no trace and does not stop the next one`() {
        mp3("Lalka/01.mp3", 'a')
        refresh(source())
        val gone = book("Lalka").copy(id = 99)
        assertFailsWith<BookGone> { runBlocking { library.save(gone, Listening(0)).await() } }
        assertEquals(1, query("SELECT id FROM cycle").size)
        listen("Lalka", TrackPosition(0, 900))
        assertEquals(TrackPosition(0, 900), book("Lalka").listening.place)
    }

    @Test
    fun `settings and new books use the chosen values`() {
        val chosen = PlaybackSettings(30_000, 60_000, 150)
        runBlocking { library.save(chosen) }
        assertEquals(chosen, runBlocking { library.settings() })
        mp3("Lalka/01.mp3", 'a')
        refresh(source())
        assertEquals(150, book("Lalka").listening.ratePercent)
        val own = Revision(mapOf(library.installation to 1))
        assertEquals(own, book("Lalka").listening.rateRevision)

        // From an app that did not count the default speed as a change yet.
        runBlocking {
            library.write { run("UPDATE listening SET rate_revision = '{}'") }
            library.close()
            library.open()
        }
        assertEquals(own, book("Lalka").listening.rateRevision)
    }

    private fun finish(title: String) = book(title).let {
        runBlocking { library.save(it, it.listening.finish(library.installation, 2_000)).await() }
    }

    private fun Book.saveAt(offsetMs: Long) = TrackPosition(0, offsetMs).let {
        runBlocking { library.save(this@saveAt, listening.move(it, it, null, clock, library.installation), isPlaying = true).await() }
    }

    /** Imports an equal copy of the book A and gives it as it was before it was joined. */
    private fun joinCopy(id: Long): Book {
        mp3("B/01.mp3", 'a')
        var open: Book? = null
        runBlocking { importer.refresh(id) { _, _ -> if (hasBook("B")) open = open ?: book("B") } }
        return open!!
    }

    @Test
    fun `a late save of a joined copy keeps the finished cycle`() {
        mp3("A/01.mp3", 'a')
        val id = source()
        refresh(id)
        finish("A")
        val late = joinCopy(id)
        assertEquals(listOf("1"), query("SELECT id FROM cycle"))
        listOf(800L, 900L).forEach { late.saveAt(it) }
        assertEquals(TrackPosition(0, 900) to null, book("A").listening.let { it.place to it.finishedAtMs })
        assertEquals(listOf(null, "2000"), query("SELECT finished_at FROM cycle ORDER BY finished_at"))
    }

    @Test
    fun `a late save of the kept book keeps the finished cycle of the joined copy`() {
        mp3("A/01.mp3", 'a')
        val id = source()
        refresh(id)
        val open = book("A")
        mp3("B/01.mp3", 'a')
        runBlocking { importer.refresh(id) { _, _ -> if (hasBook("B")) finish("B") } }
        assertEquals(2_000, book("A").listening.finishedAtMs)
        open.saveAt(800)
        assertEquals(listOf("2000"), query("SELECT finished_at FROM cycle WHERE finished_at IS NOT NULL"))
    }

    @Test
    fun `a book finished after a merge stays finished after a late save`() {
        mp3("A/01.mp3", 'a')
        val id = source()
        refresh(id)
        val late = joinCopy(id)
        finish("A")
        listOf(800L, 900L).forEach { late.saveAt(it) }
        assertEquals(TrackPosition(0, 900), book("A").listening.place)
        assertEquals(listOf(null, "2000"), query("SELECT finished_at FROM cycle ORDER BY finished_at"))
    }

    private fun refreshUntil(id: Long, read: Int) = assertFailsWith<CancellationException> {
        runBlocking { importer.refresh(id) { done, _ -> if (done == read) throw CancellationException() } }
    }

    @Test
    fun `a file replaced before its first reading waits for the user`() {
        mp3("Lalka/01.mp3", 'a')
        mp3("Lalka/02.mp3", 'b')
        val id = source()
        refreshUntil(id, 1)
        listen("Lalka", TrackPosition(1, 1_500))
        mp3("Lalka/02.mp3", 'x', FRAMES * 2)
        // Also before the import has noticed.
        assertEquals(listOf("01.mp3"), playable("Lalka"))
        refresh(id)
        assertEquals(BookProblem.CHANGED, books().single().problem)
        assertEquals(listOf("01.mp3"), playable("Lalka"))
        runBlocking { importer.acceptChanged(books().single().id) }
        refresh(id)
        assertNull(books().single().problem)
        assertEquals(listOf("01.mp3", "02.mp3"), playable("Lalka"))
        assertEquals(TrackPosition(1, 1_500), book("Lalka").listening.place)
    }

    @Test
    fun `a replaced file that is known but not read yet does not play`() {
        mp3("Lalka/01.mp3", 'a')
        mp3("Lalka/02.mp3", 'b')
        val id = source()
        refreshUntil(id, 1)
        listen("Lalka", TrackPosition(1, 1_500))
        mp3("Lalka/02.mp3", 'x', FRAMES * 2)
        refreshUntil(id, 0)
        assertEquals(listOf("01.mp3"), playable("Lalka"))
    }

    @Test
    fun `a file replaced after the listing is read with the next import`() {
        mp3("Lalka/01.mp3", 'a')
        val id = source()
        runBlocking {
            importer.refresh(id) { done, _ ->
                if (done > 0 || !hasBook("Lalka")) return@refresh
                listen("Lalka", TrackPosition(0, 1_500))
                mp3("Lalka/01.mp3", 'x', FRAMES * 2)
            }
        }
        assertEquals(emptyList(), playable("Lalka"))
        refresh(id)
        assertEquals(BookProblem.CHANGED, books().single().problem)
    }

    @Test
    fun `a moved source does not play another recording before it is read`() {
        mp3("Lalka/01.mp3", 'a')
        mp3("inny/Lalka/01.mp3", 'x', FRAMES * 2)
        mp3("kopia/Lalka/01.mp3", 'a')
        val id = source(SourceKind.BOOK, root.resolve("Lalka"))
        refresh(id)
        assertEquals(listOf("01.mp3"), playable("Lalka"))
        runBlocking { importer.moveSource(id, root.resolve("inny/Lalka").path, "Lalka") }
        assertEquals(emptyList(), playable("Lalka"))
        runBlocking { importer.moveSource(id, root.resolve("kopia/Lalka").path, "Lalka") }
        assertEquals(listOf("01.mp3"), playable("Lalka"))
    }

    private fun mp4(content: String, size: Int): ByteArray = ByteBuffer.allocate(24 + size)
        .putInt(16).put("ftypM4B ".toByteArray()).putInt(0).putInt(size + 8).put("mdat$content".toByteArray()).array()

    private fun m4b(path: String, content: String, size: Int = 200, startMs: Long = 0, durationMs: Long = 120_000) {
        root.resolve(path).apply { parentFile!!.mkdirs() }.writeBytes(mp4(content, size))
        tags[path.substringAfterLast('/')] = FileInfo(Tags(), listOf(FileChapter(content, startMs)), durationMs)
    }

    private fun chapters(title: String) = book(title).chapters.map { it.title }

    @Test
    fun `an accepted file brings its chapters and limits the place`() {
        m4b("Solaris/a.m4b", "Dawny", startMs = 90_000)
        val id = source()
        refresh(id)
        listen("Solaris", TrackPosition(0, 100_000))
        val revision = book("Solaris").listening.revision
        m4b("Solaris/a.m4b", "Nowy", 400, 30_000, 60_000)
        refresh(id)
        runBlocking { importer.acceptChanged(books().single().id) }
        refresh(id)
        val book = book("Solaris")
        assertEquals(listOf(ChapterStart("Nowy", TrackPosition(0, 30_000))), book.embeddedChapters)
        assertEquals(TrackPosition(0, 60_000) to TrackPosition(0, 60_000), book.listening.let { it.place to it.furthest })
        assertEquals(revision, book.listening.revision)
        assertEquals(60_000L to 60_000L, books().single().let { it.placeMs to it.furthestMs })
        assertEquals(listOf("100000"), query("SELECT place_ms FROM history"))
    }

    @Test
    fun `nothing of another recording is used before the decision`() {
        listOf(false, true).forEachIndexed { index, isCutFirst ->
            val title = "Solaris $index"
            m4b("$title/cz 1.m4b", "Pierwszy$index")
            m4b("$title/cz 2.m4b", "Drugi$index")
            val id = source(SourceKind.BOOK, root.resolve(title))
            refreshUntil(id, 1)
            listen(title, TrackPosition(1, 90_000))
            m4b("$title/cz 2.m4b", "Obcy$index", 400, durationMs = 60_000)
            if (isCutFirst) {
                val file = root.resolve("$title/cz 2.m4b")
                val whole = file.readBytes()
                file.writeBytes(whole.copyOf(whole.size - 50))
                refresh(id)
                assertEquals(listOf("cz 1.m4b"), playable(title))
                file.writeBytes(whole)
            }
            refresh(id)
            assertEquals(BookProblem.CHANGED, books().single { it.title == title }.problem)
            val waiting = book(title)
            assertEquals(listOf("Pierwszy$index", "Drugi$index"), chapters(title))
            assertEquals(listOf<Long?>(120_000, 120_000), waiting.durationsMs)
            assertEquals(TrackPosition(1, 90_000), waiting.listening.place)
            runBlocking { importer.acceptChanged(waiting.id) }
            refresh(id)
            assertEquals(listOf("Pierwszy$index", "Obcy$index"), chapters(title))
            assertEquals(listOf<Long?>(120_000, 60_000), book(title).durationsMs)
            assertEquals(TrackPosition(1, 60_000), book(title).listening.place)
        }
    }

    @Test
    fun `a file added next to a changed one does not bring its chapters`() {
        m4b("Solaris/cz 1.m4b", "Pierwszy")
        m4b("Solaris/cz 2.m4b", "Drugi")
        val id = source()
        refresh(id)
        listen("Solaris", TrackPosition(1, 90_000))
        m4b("Solaris/cz 2.m4b", "Obcy", 400)
        m4b("Solaris/cz 3.m4b", "Trzeci")
        refresh(id)
        assertEquals(BookProblem.CHANGED, books().single().problem)
        assertEquals(listOf("Pierwszy", "Drugi", "Trzeci"), chapters("Solaris"))
    }

    @Test
    fun `a missing file keeps its chapters while another is accepted or added`() {
        m4b("Solaris/cz 1.m4b", "Pierwszy")
        m4b("Solaris/cz 2.m4b", "Drugi")
        val id = source()
        refresh(id)
        val first = root.resolve("Solaris/cz 1.m4b")
        val aside = root.resolve("odłożony.tmp")
        first.renameTo(aside)
        m4b("Solaris/cz 2.m4b", "Nowy", 400)
        refresh(id)
        runBlocking { importer.acceptChanged(books().single().id) }
        refresh(id)
        assertEquals(listOf("Pierwszy", "Nowy"), chapters("Solaris"))
        m4b("Solaris/cz 3.m4b", "Trzeci")
        refresh(id)
        aside.renameTo(first)
        refresh(id)
        assertNull(books().single().problem)
        assertEquals(setOf("Pierwszy", "Nowy", "Trzeci"), chapters("Solaris").toSet())
    }

    @Test
    fun `a file read again after a failure brings its chapters`() {
        m4b("Solaris/a.m4b", "Przybysz")
        val info = tags.remove("a.m4b")!!
        val id = source()
        refresh(id)
        assertEquals(BookProblem.DAMAGED, books().single().problem)
        tags["a.m4b"] = info
        runBlocking { importer.retryDamaged(books().single().id) }
        refresh(id)
        assertNull(books().single().problem)
        assertEquals(listOf("Przybysz"), chapters("Solaris"))
    }

    @Test
    fun `a cut M4B is damaged and its declared length does not count`() {
        m4b("Solaris/a.m4b", "Przybysz", 400)
        val file = root.resolve("Solaris/a.m4b")
        val whole = file.readBytes()
        file.writeBytes(whole.copyOf(whole.size - 50))
        val id = source()
        refresh(id)
        assertEquals(BookProblem.DAMAGED to null, books().single().let { it.problem to it.lengthMs })
        file.writeBytes(whole)
        refresh(id)
        assertEquals(null to 120_000L, books().single().let { it.problem to it.lengthMs })
        assertEquals(listOf("Przybysz"), chapters("Solaris"))
    }

    @Test
    fun `an import shows itself before it reads the tags`() {
        mp3("Lalka/01.mp3", 'a')
        val id = source()
        refreshUntil(id, 0)
        assertEquals(emptyList(), readTags)
        assertEquals(0, books().size)
    }
}
