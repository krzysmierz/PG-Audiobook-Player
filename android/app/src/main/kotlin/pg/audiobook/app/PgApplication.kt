package pg.audiobook.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.util.Log
import androidx.core.content.edit
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import pg.audiobook.domain.Book
import pg.audiobook.domain.Listening
import pg.audiobook.domain.PlaybackSettings
import pg.audiobook.domain.SplitRule
import pg.audiobook.library.Backup
import pg.audiobook.library.Database
import pg.audiobook.library.DatabaseProblem
import pg.audiobook.library.DocumentTrees
import pg.audiobook.library.Importer
import pg.audiobook.library.Library
import pg.audiobook.library.LibraryBook
import pg.audiobook.library.Source
import pg.audiobook.library.SourceKind
import pg.audiobook.library.SourceState
import pg.audiobook.library.TrackFile
import pg.audiobook.library.Undecided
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

class OpenedBook(val book: Book, val cover: ByteArray?)

/** Connects the library with the player and the screens. Lives as long as the process. Main thread only. */
class AppModel(private val context: Context) {
    private val scope = MainScope()
    private val trees = DocumentTrees(context.contentResolver)
    private val library = Library(Database(context.filesDir.resolve("biblioteka"), BundledSQLiteDriver()))
    private val importer = Importer(library, trees, MediaTagReader(context), { context.getString(R.string.chapter_number, it) })
    val store = SavingStore(library, scope)
    val local = LocalSettings(context)

    private val startups = MutableStateFlow<Startup>(Startup.Opening)
    val startup: StateFlow<Startup> = startups
    private val shelves = MutableStateFlow<Shelf?>(null)
    val shelf: StateFlow<Shelf?> = shelves
    private val playback = MutableStateFlow(PlaybackSettings())
    val settings: StateFlow<PlaybackSettings> = playback
    private val importProgress = MutableStateFlow<ImportProgress?>(null)
    val importing: StateFlow<ImportProgress?> = importProgress
    private var importJob: Job? = null

    init {
        // The folder of the database is created here, before its first use.
        context.filesDir.resolve("biblioteka").mkdirs()
        opening { library.open() }
        scope.launch { followChanges() }
        scope.launch { followListening() }
        scope.launch { importer.merged.collect { merged -> if (local.lastBook == merged.from) replaceOpenBook(merged.into) } }
    }

    private fun opening(open: suspend () -> Unit) {
        startups.value = Startup.Opening
        scope.launch {
            try {
                open()
                playback.value = library.settings()
                showChanges()
                startups.value = Startup.Ready
                runLogged("daily copy") { library.backUpDaily() }
            } catch (e: DatabaseProblem) {
                Log.e("AppModel", "The library cannot be opened", e)
                startups.value = Startup.Blocked(e, library.backups())
            }
        }
    }

    fun retryOpening() = opening { library.open() }
    fun restore(backup: Backup) = replacingLibrary { library.restore(backup) }
    fun startEmpty() = replacingLibrary { library.startEmpty() }

    private fun replacingLibrary(replace: suspend () -> Unit) {
        PlaybackService.player.value?.close()
        val running = importJob
        opening {
            running?.cancel()
            running?.join()
            replace()
        }
    }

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
            shelves.value = Shelf(library.books(), importer.sources(), importer.undecided())
            refreshOpenBook()
        }
    }

    /** An import can learn lengths and chapters of the book being played, or get its files back. */
    private suspend fun refreshOpenBook() {
        val player = PlaybackService.player.value ?: return
        val open = player.state.value.book ?: return
        val found = library.book(open.id) ?: return
        val isSame = found.tracks == open.tracks.map { it.copy(uri = null) } && found.embeddedChapters == open.embeddedChapters
        if (isSame && open.tracks.none { it.uri == null }) return
        val loaded = load(open.id) ?: return
        if (loaded.book.tracks != open.tracks || !isSame) player.open(loaded.book, loaded.cover)
    }

    private suspend fun replaceOpenBook(id: Long) {
        val player = PlaybackService.player.value
        val wasPlaying = player?.state?.value?.isPlaying == true
        open(id)
        if (wasPlaying) player.play()
    }

    suspend fun cover(hash: String): ByteArray? = library.cover(hash)
    suspend fun sourceOf(book: Long): Source? = library.sourceOf(book)?.let { id -> shelves.value?.sources?.firstOrNull { it.id == id } }
    suspend fun files(book: Long): List<TrackFile> = library.trackFiles(book)

    // Books

    /** Without looking for its files. */
    suspend fun describe(id: Long): Book? = library.book(id)

    suspend fun load(id: Long): OpenedBook? {
        awaitReady()
        val book = library.book(id) ?: return null
        val uris = withContext(Dispatchers.IO) {
            library.files(id).groupBy { it.location }.flatMap { (location, files) ->
                try {
                    val found = trees.find(location, files.map { it.path })
                    files.mapNotNull { file -> found[file.path]?.let { file.trackId to it } }
                } catch (e: IOException) {
                    emptyList()
                } catch (e: SecurityException) {
                    emptyList()
                }
            }.toMap()
        }
        return OpenedBook(book.copy(tracks = book.tracks.map { it.copy(uri = uris[it.id]) }), book.coverHash?.let { library.cover(it) })
    }

    /** Puts the book in the player without starting it. */
    suspend fun open(id: Long) {
        val player = PlaybackService.player.first { it != null }!!
        if (player.state.value.book?.id == id) return
        val loaded = load(id) ?: return
        player.open(loaded.book, loaded.cover)
        local.lastBook = id
    }

    /** Changes a book that does not have to be open. */
    fun change(id: Long, edit: Listening.(installation: String) -> Listening) = scope.launch {
        val book = library.book(id) ?: return@launch
        runLogged("change") { library.save(book, book.listening.edit(library.installation)).await() }
        showChanges()
    }

    fun setShelved(id: Long, isShelved: Boolean) = scope.launch { runLogged("shelving") { library.setShelved(id, isShelved) } }

    fun save(settings: PlaybackSettings) {
        playback.value = settings
        scope.launch { runLogged("settings") { library.save(settings) } }
    }

    // Import

    fun add(kind: SourceKind, tree: Uri) = scope.launch {
        keepAccess(tree)
        importer.addSource(kind, tree.toString(), folderName(tree))
        startImport(isManual = true)
    }

    fun move(source: Long, tree: Uri) = scope.launch {
        keepAccess(tree)
        importer.moveSource(source, tree.toString(), folderName(tree))
        startImport(isManual = true)
    }

    fun remove(source: Source) = scope.launch {
        cancelImport()?.join()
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
        val previous = importJob
        if (previous?.isActive == true && !isManual) return
        importJob = scope.launch {
            awaitReady()
            previous?.join()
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
    }

    fun cancelImport(): Job? = importJob?.also { it.cancel() }
    fun dismissImport() {
        importProgress.value = null
    }

    fun decide(undecided: Undecided, rule: SplitRule) = scope.launch {
        importer.decide(undecided, rule)
        if (rule != SplitRule.SKIP) startImport(isManual = true)
    }

    fun acceptChanged(book: Long) = scope.launch {
        importer.acceptChanged(book)
        startImport(isManual = true)
    }

    fun separateChanged(book: Long) = scope.launch {
        importer.separateChanged(book)
        startImport(isManual = true)
    }

    fun retryDamaged(book: Long) = scope.launch {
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
enum class LibraryView { CONTINUE, ALL, RECENT, FINISHED, ATTENTION }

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
