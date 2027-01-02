package pg.audiobook.link

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.File
import java.io.FileInputStream
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.coroutines.CoroutineContext
import pg.audiobook.domain.Book
import pg.audiobook.domain.FileInfo
import pg.audiobook.domain.Listening
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.SyncedPlayer
import pg.audiobook.domain.TagReader
import pg.audiobook.domain.Tags
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.toHistory
import pg.audiobook.library.BookSync
import pg.audiobook.library.Database
import pg.audiobook.library.Importer
import pg.audiobook.library.Library
import pg.audiobook.library.Listing
import pg.audiobook.library.SharedLibrary
import pg.audiobook.library.SourceFile
import pg.audiobook.library.SourceKind
import pg.audiobook.library.SourceReader
import pg.audiobook.domain.Side

/** The phone with its real library and synchronization. Only the sound, the system and the screens are missing. */
class TestPhone(private val folder: File, private val main: CoroutineContext, clockMs: () -> Long) {
    private val files = object : SourceReader {
        override fun list(location: String): Listing {
            val root = File(location)
            val found = root.walkTopDown().filter { it.isFile }
                .map { SourceFile(it.relativeTo(root).path, it.path, it.length(), it.lastModified()) }.toList()
            return Listing(found.sortedBy { it.path }, emptyList())
        }

        override fun find(location: String, paths: Collection<String>) = list(location).audio.filter { it.path in paths }.associateBy { it.path }
        override fun open(uri: String) = FileInputStream(uri)
    }
    private val tags = object : TagReader {
        override suspend fun read(uri: String) = FileInfo(Tags(), emptyList(), null)
        override suspend fun cover(uri: String): ByteArray? = null
    }
    private val scope = CoroutineScope(main + SupervisorJob())
    val library = Library(Database(folder.apply { mkdirs() }, BundledSQLiteDriver()))
    val shared = SharedLibrary(library, Side.PHONE)
    private val importer = Importer(library, files, tags, { "Rozdział $it" })
    val player = Player()
    var isDiskFull = false

    /** Runs on the main thread before every change of a book by synchronization. */
    var beforeChange: () -> Unit = {}
    private val books = BookSync(library, shared, { player }, { beforeChange().let { isDiskFull } }) {}
    val sync = PhoneSync(books, scope, clockMs)

    init {
        player.onChange = sync::playerChanged
        runBlocking { library.open() }
        scope.launch { library.sharedChanges.collect { sync.libraryChanged() } }
    }

    fun import(source: File) = runBlocking { importer.refresh(importer.addSource(SourceKind.LIBRARY, source.path, source.name)) }
    fun forget(source: File) = runBlocking { importer.removeSource(importer.sources().single { it.location == source.path }.id) }
    /** The user confirms that the changed files are the same recording. */
    fun acceptChanged(title: String) = runBlocking {
        importer.acceptChanged(row(title)!!.id)
        importer.sources().forEach { importer.refresh(it.id) }
    }
    fun row(title: String) = runBlocking { library.books() }.filter { it.title == title }.maxByOrNull { it.hasCopy }
    fun book(title: String): Book = runBlocking { library.book(row(title)!!.id)!! }
    fun history(title: String) = runBlocking { library.history(row(title)!!.id) }

    /** The newest listening, which for the open book is in the player. */
    fun listening(title: String): Listening = player.openBook?.takeIf { it.title == title }?.let { player.openListening } ?: book(title).listening

    fun open(title: String) = onMain { player.open(book(title)) }
    fun <T> onMain(block: () -> T): T = runBlocking(main) { block() }

    fun undo(title: String) = onMain {
        val last = history(title).first { !it.isUndone }
        player.edit(remembers = true) { undo(last.entry, last.finishedAtMs, last.cycleFurthest, it, System.currentTimeMillis()) }
        runBlocking { library.markUndone(last.id) }
        player.onChange(PlayerChange.MOVED)
    }

    fun close() = runBlocking { library.close() }

    /** Without sound. Every command moves the place at once. Only on the main thread. */
    inner class Player : SyncedPlayer {
        override var openBook: Book? = null
        override var openListening: Listening? = null
        override var isActive = false
        var onChange: (PlayerChange) -> Unit = {}
        var hasSound = true

        fun open(book: Book) {
            isActive = false
            openBook = book
            openListening = book.listening
            onChange(PlayerChange.OPENED)
        }

        override fun saveNow() = Unit
        override fun take(listening: Listening): () -> Unit {
            val old = openListening
            openListening = listening
            return { openListening = old }
        }

        override suspend fun isAdvancing() = isActive && hasSound

        fun play() {
            isActive = true
            onChange(PlayerChange.STARTED)
        }

        override fun pause() {
            isActive = false
            onChange(PlayerChange.PAUSED)
        }

        fun seek(track: Int, offsetMs: Long) {
            edit(remembers = true) { move(TrackPosition(track, offsetMs), furthest, null, System.currentTimeMillis(), it) }
            onChange(PlayerChange.MOVED)
        }

        fun listen(ms: Long) {
            edit {
                val to = place.copy(offsetMs = place.offsetMs + ms)
                move(to, maxOf(furthest, to), null, System.currentTimeMillis(), it)
            }
            onChange(if (isActive) PlayerChange.PROGRESS else PlayerChange.PAUSED)
        }

        fun setRate(percent: Int) {
            edit { withRate(percent, it) }
            onChange(PlayerChange.RATE)
        }

        fun startCycle() {
            edit(remembers = true) { startCycle(UUID.randomUUID().toString(), it, System.currentTimeMillis()) }
            onChange(PlayerChange.MOVED)
        }

        fun finish() {
            edit { finish(it, System.currentTimeMillis()) }
            onChange(PlayerChange.MOVED)
        }

        fun edit(remembers: Boolean = false, change: Listening.(String) -> Listening) {
            val old = openListening!!
            openListening = old.change(library.installation)
            val history = if (remembers && !old.isUntouched) listOf(old.toHistory(System.currentTimeMillis())) else emptyList()
            library.save(openBook!!, openListening!!, history, isActive)
        }
    }
}
