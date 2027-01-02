package pg.audiobook.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import android.widget.Toast
import androidx.core.content.edit
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import pg.audiobook.domain.Book
import pg.audiobook.domain.Listening
import pg.audiobook.domain.PlaybackSettings
import pg.audiobook.domain.Side
import pg.audiobook.domain.SplitRule
import pg.audiobook.domain.moved
import pg.audiobook.library.Backup
import pg.audiobook.library.BookFile
import pg.audiobook.library.BookSync
import pg.audiobook.library.Database
import pg.audiobook.library.DatabaseProblem
import pg.audiobook.library.DocumentTrees
import pg.audiobook.library.Importer
import pg.audiobook.library.Library
import pg.audiobook.library.LibraryBook
import pg.audiobook.library.Merged
import pg.audiobook.library.PastPlace
import pg.audiobook.library.SharedLibrary
import pg.audiobook.library.Source
import pg.audiobook.library.SourceKind
import pg.audiobook.library.SourceState
import pg.audiobook.library.TrackFile
import pg.audiobook.library.Undecided
import pg.audiobook.library.locate
import pg.audiobook.media.BookPlayer
import pg.audiobook.media.MediaTagReader

class PgApplication : Application() {
    lateinit var model: AppModel
        private set

    override fun onCreate() {
        super.onCreate()
        model = AppModel(this)
    }
}

val Context.appModel get() = (applicationContext as PgApplication).model

sealed interface Startup {
    data object Opening : Startup
    data object Ready : Startup
    data class Blocked(val problem: DatabaseProblem, val backups: List<Backup>) : Startup
}

data class ImportProgress(val done: Int, val total: Int, val isRunning: Boolean)

/** Everything the lists show. */
data class Shelf(val books: List<LibraryBook> = emptyList(), val sources: List<Source> = emptyList(), val undecided: List<Undecided> = emptyList())

class OpenedBook(val book: Book, val cover: ByteArray?, val files: List<BookFile>)

private const val COPY_CHECK_MS = 3_600_000L

/** Connects the library with the player and the screens. Lives as long as the process. Main thread only. */
class AppModel(private val context: Context) {
    private val scope = MainScope()
    private val trees = DocumentTrees(context.contentResolver)
    private val library = Library(Database(context.filesDir.resolve("biblioteka"), BundledSQLiteDriver()))
    private val importer = Importer(library, trees, MediaTagReader(context), { context.getString(R.string.chapter_number, it) })
    val store = SavingStore(library::save, { library.installation }, scope)
    val local = LocalSettings(context)
    private val shared = SharedLibrary(library, Side.PHONE)
    private val books = BookSync(library, shared, { PlaybackService.player.value }, { store.isNotSaved.value }, ::followMac)
    val mac = MacModel(context, scope, books, { runLogged("end of the pair") { shared.forgetPartner() } }, ::awaitReady)

    /** Raised when the Mac has changed the listening of a book outside the player. */
    private var changesByMac = 0

    private val startups = MutableStateFlow<Startup>(Startup.Opening)
    val startup: StateFlow<Startup> = startups
    private val shelves = MutableStateFlow<Shelf?>(null)
    val shelf: StateFlow<Shelf?> = shelves
    private val playback = MutableStateFlow(PlaybackSettings())
    val settings: StateFlow<PlaybackSettings> = playback
    private val importProgress = MutableStateFlow<ImportProgress?>(null)
    val importing: StateFlow<ImportProgress?> = importProgress

    /** The running import and those that wait for it. */
    private val imports = SupervisorJob(scope.coroutineContext.job)
    private val importTurn = Mutex()
    private var opening: Job? = null

    /** Raised by every request for a book, so a slow one cannot replace the next. */
    private var requests = 0

    /** Where the files of the book in the player were found. */
    private var openFiles = emptyList<BookFile>()

    init {
        // The folder of the database is created here, before its first use.
        context.filesDir.resolve("biblioteka").mkdirs()
        opening { library.open() }
        scope.launch { followChanges() }
        scope.launch { followListening() }
        scope.launch { library.sharedChanges.collect { mac.sync.libraryChanged() } }
        scope.launch {
            PlaybackService.player.collectLatest { player ->
                if (player == null) return@collectLatest mac.listeningChanged(false)
                player.onChange = mac.sync::playerChanged
                player.state.map { it.isPlaying }.distinctUntilChanged().collect(mac::listeningChanged)
            }
        }
        scope.launch { importer.merged.collect { runLogged("merged book") { followMerged(it) } } }
        scope.launch {
            while (true) {
                delay(COPY_CHECK_MS)
                backUpDaily()
            }
        }
    }

    private fun opening(open: suspend () -> Unit) {
        if (opening?.isActive == true) return
        opening = scope.launch {
            startups.value = Startup.Opening
            try {
                open()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e("AppModel", "The library cannot be opened", e)
                if (!library.isOpen()) {
                    startups.value = Startup.Blocked(e as? DatabaseProblem ?: DatabaseProblem.Unavailable(e), library.backups())
                    return@launch
                }
                tell(R.string.restore_failed)
            }
            runLogged("settings") { playback.value = library.settings() }
            showChanges()
            startups.value = Startup.Ready
            backUpDaily()
        }
    }

    fun retryOpening() = opening { library.open() }
    fun restore(backup: Backup) = replacingLibrary { library.restore(backup) }
    fun startEmpty() = replacingLibrary { library.startEmpty() }

    private fun replacingLibrary(replace: suspend () -> Unit) {
        if (opening?.isActive == true) return
        requests++
        PlaybackService.player.value?.close()
        store.clear()
        opening {
            cancelImport().joinAll()
            mac.pauseFor(replace)
        }
        scope.launch {
            awaitReady()
            local.lastBook?.let { open(it) }
            startImport()
        }
    }

    /** A book that is not in the player has another listening now. It can have been opened in the meantime. */
    private suspend fun followMac(book: Long) {
        changesByMac++
        val player = PlaybackService.player.value ?: return
        if (player.state.value.book?.id == book) reopen(player, book)
    }

    /** Once a day, whenever the app happens to work. */
    fun backUpDaily() = scope.launch {
        if (startups.value == Startup.Ready) runLogged("daily copy") { library.backUpDaily() }
    }

    private fun tell(text: Int) = Toast.makeText(context, text, Toast.LENGTH_LONG).show()

    suspend fun backups(): List<Backup> = library.backups()
    suspend fun backUp(): Boolean = runLogged("copy") { library.backUp() }

    /** Waits until the library is open. Suspends for as long as the user has to decide about a damaged one. */
    suspend fun awaitReady() {
        startups.first { it == Startup.Ready }
    }

    // Lists

    @OptIn(FlowPreview::class)
    private suspend fun followChanges() {
        library.changes.debounce(300).collect {
            if (startups.value == Startup.Ready) showChanges()
        }
    }

    /** Set by the screen. Nobody looks at the lists in the background, where only the player works. */
    val isVisible = MutableStateFlow(false)

    @OptIn(FlowPreview::class)
    private suspend fun followListening() {
        combine(library.saves, isVisible) { saves, isVisible -> saves.takeIf { isVisible } }.debounce(300).collect { saves ->
            if (saves != null && startups.value == Startup.Ready) runLogged("lists") { shelves.value = shelves.value?.copy(books = library.books()) }
        }
    }

    private suspend fun showChanges() {
        runLogged("lists") {
            // The Mac can have changed them.
            playback.value = library.settings()
            shelves.value = Shelf(library.books(), importer.sources(), importer.undecided())
            closeRemovedBook()
            refreshOpenBook()
        }
    }

    private suspend fun closeRemovedBook() {
        val player = PlaybackService.player.value ?: return
        val open = player.state.value.book?.id ?: return
        if (library.book(open) != null || player.state.value.book?.id != open) return
        // A merged copy takes its place a moment later.
        if (library.isJoined(open)) return
        player.close()
        local.lastBook = null
    }

    /** An import can learn lengths and chapters of the book being played, or find out that its files moved, changed or are gone. */
    private suspend fun refreshOpenBook() {
        val player = PlaybackService.player.value ?: return
        val open = player.state.value.book ?: return
        val files = library.files(open.id)
        val found = library.book(open.id) ?: return
        val isSame = found.tracks == open.tracks.map { it.copy(uri = null) } && found.embeddedChapters == open.embeddedChapters && files == openFiles
        val unopened = open.tracks.filter { it.uri == null }.map { it.id }
        // After an error the same path can lead to another document.
        if (isSame && files.none { it.trackId in unopened } && player.state.value.brokenTrack == null) return
        val loaded = load(open.id) ?: return
        if (PlaybackService.player.value !== player || player.state.value.book?.id != open.id) return
        openFiles = loaded.files
        if (loaded.book.tracks != open.tracks || !isSame) player.open(loaded.book, loaded.cover)
    }

    private suspend fun followMerged(merged: Merged) {
        if (local.lastBook == merged.from) local.lastBook = merged.into
        store.retryNow()
        val player = PlaybackService.player.value ?: return
        when (player.state.value.book?.id) {
            merged.from -> reopen(player, merged.into)
            // The place could have come from the other copy. While this one plays, its own is the newer one.
            merged.into -> if (!player.state.value.isPlaying) reopen(player, merged.into)
        }
    }

    /** Drops what the player knows, because the library knows better. */
    private suspend fun reopen(player: BookPlayer, id: Long) {
        val open = player.state.value.book?.id
        val loaded = load(id) ?: return
        var listening: Listening
        do {
            if (PlaybackService.player.value !== player || player.state.value.book?.id != open) return
            // Saves of a merged book reach the other one, so what the user has done meanwhile is read from there.
            if (open != id) player.saveNow()
            val seen = player.state.value.listening
            val newest = describe(id) ?: return
            listening = newest.listening.moved(newest.tracks, loaded.book.tracks) ?: return
        } while (player.state.value.listening != seen)
        val wasPlaying = player.state.value.isPlaying
        player.close()
        openFiles = loaded.files
        player.open(loaded.book.copy(listening = listening), loaded.cover)
        if (wasPlaying) player.play()
    }

    suspend fun cover(hash: String): ByteArray? = library.cover(hash)
    suspend fun sourceOf(book: Long): Source? = library.sourceOf(book)?.let { id -> shelves.value?.sources?.firstOrNull { it.id == id } }
    suspend fun files(book: Long): List<TrackFile> = library.trackFiles(book)

    // Books

    /** Without looking for its files. */
    suspend fun describe(id: Long): Book? = library.book(id)?.let(store::withUnsaved)

    suspend fun history(book: Long): List<PastPlace> = library.history(book)

    /** **Cofnij** to a place from the history, in the book that is open in the player. */
    fun undo(past: PastPlace) {
        val player = PlaybackService.player.value ?: return
        player.undo(past.entry, past.finishedAtMs, past.cycleFurthest)
        editing("undo") { library.markUndone(past.id) }
    }

    fun setLinked(id: Long, uid: String?) = editing("link") { library.setLinked(id, uid) }

    /** **Usuń dane książki**, on both devices. */
    fun removeBook(id: Long) = editing("removal") {
        if (!shared.remove(id, isPaired = mac.state.value.mac != null)) tell(R.string.remove_refused)
    }

    private suspend fun load(id: Long): OpenedBook? {
        awaitReady()
        val files = library.files(id)
        val uris = withContext(Dispatchers.IO) { trees.locate(files) }
        // Read last, so that it has the newest place.
        val book = describe(id) ?: return null
        val cover = book.coverHash?.let { library.cover(it) }
        return OpenedBook(book.copy(tracks = book.tracks.map { it.copy(uri = uris[it.id]) }), cover, files)
    }

    /** Puts the book in the player without starting it. `false` when it is gone or the user has chosen another one since. */
    suspend fun open(id: Long): Boolean {
        val request = ++requests
        val player = PlaybackService.player.first { it != null }!!
        if (player.state.value.book?.id == id) return true
        var loaded: OpenedBook
        do {
            val seen = changesByMac
            loaded = load(id) ?: return false
            if (request != requests) return false
        } while (seen != changesByMac)
        openFiles = loaded.files
        player.open(loaded.book, loaded.cover)
        local.lastBook = id
        return true
    }

    /** Changes a book that does not have to be open. */
    fun change(id: Long, edit: Listening.(installation: String) -> Listening) = editing("change") {
        if (store.isUnsaved(id)) {
            val book = describe(id) ?: return@editing
            store.save(book, book.listening.edit(library.installation), emptyList(), isPlaying = false)
        } else {
            library.change(id) { it.edit(library.installation) }
        }
        shared.uidOf(id)?.let(mac.sync::bookChanged)
        showChanges()
    }

    fun setShelved(id: Long, isShelved: Boolean) = editing("shelving") { library.setShelved(id, isShelved) }

    /** A change asked for by the user, who must learn when the disk refuses it. */
    private fun editing(what: String, block: suspend () -> Unit) = scope.launch {
        if (!runLogged(what, block)) tell(R.string.change_failed)
    }

    fun save(settings: PlaybackSettings) {
        playback.value = settings
        editing("settings") { library.save(settings) }
    }

    // Import

    fun add(kind: SourceKind, tree: Uri) = editing("new folder") {
        keepAccess(tree)
        importer.addSource(kind, tree.toString(), folderName(tree))
        startImport(isManual = true)
    }

    fun move(source: Long, tree: Uri) = editing("moved folder") {
        keepAccess(tree)
        importer.moveSource(source, tree.toString(), folderName(tree))
        startImport(isManual = true)
    }

    fun remove(source: Source) = editing("removed folder") {
        cancelImport().joinAll()
        importer.removeSource(source.id)
        importProgress.value = null
    }

    private fun keepAccess(tree: Uri) =
        context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private suspend fun folderName(tree: Uri): String = withContext(Dispatchers.IO) {
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        context.contentResolver.query(folder, arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: context.getString(R.string.folder)
    }

    /** Looks for changes in all folders. After the user has cancelled one, only a [isManual] request goes on with it. */
    fun startImport(isManual: Boolean = false) {
        if (!isManual && imports.children.any { it.isActive }) return
        scope.launch(imports) {
            importTurn.withLock {
                awaitReady()
                import(isManual)
            }
        }
    }

    private suspend fun import(isManual: Boolean) {
        try {
            importer.sources().filter { isManual || it.state != SourceState.CANCELLED }.forEach { source ->
                importer.refresh(source.id) { done, total ->
                    importProgress.value = if (total == 0) null else ImportProgress(done, total, isRunning = true)
                }
            }
            importProgress.value = null
        } catch (e: CancellationException) {
            importProgress.value = importProgress.value?.copy(isRunning = false)
            throw e
        } catch (e: Exception) {
            Log.e("AppModel", "The import stopped", e)
            importProgress.value = importProgress.value?.copy(isRunning = false)
        }
    }

    fun cancelImport(): List<Job> = imports.children.toList().onEach { it.cancel() }
    fun dismissImport() {
        importProgress.value = null
    }

    fun decide(undecided: Undecided, rule: SplitRule) = editing("split") {
        importer.decide(undecided, rule)
        if (rule != SplitRule.SKIP) startImport(isManual = true)
    }

    fun acceptChanged(book: Long) = editing("changed files") {
        importer.acceptChanged(book)
        startImport(isManual = true)
    }

    fun separateChanged(book: Long) = editing("changed files") {
        importer.separateChanged(book)
        startImport(isManual = true)
    }

    fun retryDamaged(book: Long) = editing("damaged files") {
        importer.retryDamaged(book)
        startImport(isManual = true)
    }

    /** A refused write must not end the app. The place itself is repeated by [SavingStore]. */
    private suspend fun runLogged(what: String, block: suspend () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e("AppModel", "Failed: $what", e)
        false
    }
}

enum class Theme { SYSTEM, LIGHT, DARK }
enum class LibraryView { CONTINUE, ALL, RECENT, FINISHED, ON_MAC, ATTENTION }

/** Only for this device, never shared. */
class LocalSettings(context: Context) {
    private val preferences = context.getSharedPreferences("lokalne", Context.MODE_PRIVATE)
    private val themes = MutableStateFlow(Theme.valueOf(preferences.getString("theme", null) ?: Theme.SYSTEM.name))
    private val covers = MutableStateFlow(preferences.getBoolean("covers", true))
    val theme: StateFlow<Theme> = themes
    val showsCovers: StateFlow<Boolean> = covers

    fun setTheme(value: Theme) {
        themes.value = value
        preferences.edit { putString("theme", value.name) }
    }

    fun setShowsCovers(value: Boolean) {
        covers.value = value
        preferences.edit { putBoolean("covers", value) }
    }

    var lastBook: Long?
        get() = preferences.getLong("lastBook", -1).takeIf { it >= 0 }
        set(value) = preferences.edit { putLong("lastBook", value ?: -1) }

    var view: LibraryView?
        get() = preferences.getString("view", null)?.let(LibraryView::valueOf)
        set(value) = preferences.edit { putString("view", value?.name) }
}
