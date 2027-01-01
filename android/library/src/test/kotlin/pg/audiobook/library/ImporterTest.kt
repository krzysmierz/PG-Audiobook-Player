package pg.audiobook.library

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.FileInputStream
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
import pg.audiobook.domain.FileChapter
import pg.audiobook.domain.FileInfo
import pg.audiobook.domain.Listening
import pg.audiobook.domain.PlaybackSettings
import pg.audiobook.domain.SplitRule
import pg.audiobook.domain.TagReader
import pg.audiobook.domain.Tags
import pg.audiobook.domain.TrackPosition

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

        override fun find(location: String, paths: Collection<String>) = paths.associateWith { File(location, it).path }
        override fun open(uri: String) = FileInputStream(uri).also { openedFiles++ }
    }
    private val reader = object : TagReader {
        override suspend fun read(uri: String) = tags[File(uri).name] ?: FileInfo(Tags(), emptyList(), null)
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
    private fun book(title: String) = runBlocking { library.book(books().single { it.title == title }.id)!! }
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
                if (!listened) listen("B", TrackPosition(0, 900))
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
    }
}
