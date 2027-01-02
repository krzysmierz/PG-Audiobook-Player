package pg.audiobook.app

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import pg.audiobook.domain.Book
import pg.audiobook.domain.HistoryEntry
import pg.audiobook.domain.Listening
import pg.audiobook.domain.moved
import pg.audiobook.library.BookGone
import pg.audiobook.media.ListeningStore

private const val RETRY_MS = 5_000L

/** [pg.audiobook.library.Library.save], which ends the saves in the order they began. */
typealias SaveListening = (Book, Listening, List<HistoryEntry>, Boolean) -> Deferred<Unit>

/** Repeats refused saves until they succeed, also for a book that is no longer open. Main thread only. */
class SavingStore(private val saveToDisk: SaveListening, private val ownInstallation: () -> String, private val scope: CoroutineScope) : ListeningStore {
    /** The newest state of a book that is not known to be on disk. */
    private class Unsaved(var book: Book, var listening: Listening, var isPlaying: Boolean) {
        /** Of the last write, also a repeated one. Only its success proves that nothing is left to save. */
        var number = 0
        var isRefused = false

        /** From refused saves, with the book whose files it points to. */
        var history: List<Pair<Book, HistoryEntry>> = emptyList()
    }

    private val unsaved = mutableMapOf<Long, Unsaved>()
    private var retry: Job? = null
    private var lastOutcome: Job? = null
    private val notSaved = MutableStateFlow(false)

    /** Raised when another library takes over, so that nothing meant for the previous one is repeated. */
    private var generation = 0

    /** The place lives only in memory. */
    val isNotSaved: StateFlow<Boolean> = notSaved
    override val installation get() = ownInstallation()

    override fun save(book: Book, listening: Listening, history: List<HistoryEntry>, isPlaying: Boolean) {
        val state = unsaved.getOrPut(book.id) { Unsaved(book, listening, isPlaying) }
        state.book = book
        state.listening = listening
        // Until it is on disk, a pause must not hide that the user has listened.
        state.isPlaying = state.isPlaying || isPlaying
        write(state, history)
    }

    /** The book as the user left it, even when the disk still has an older place. */
    fun withUnsaved(book: Book): Book {
        val state = unsaved[book.id] ?: return book
        return book.copy(listening = state.listening.moved(state.book.tracks, book.tracks) ?: return book)
    }

    /** Also while the save is still on its way. */
    fun isUnsaved(book: Long) = book in unsaved

    fun retryNow() {
        retry?.cancel()
        unsaved.values.filter { it.isRefused }.forEach { write(it, emptyList()) }
    }

    fun clear() {
        generation++
        retry?.cancel()
        unsaved.clear()
        notSaved.value = false
    }

    private fun write(state: Unsaved, history: List<HistoryEntry>) {
        val book = state.book
        val number = ++state.number
        val started = generation
        val whole = state.history.mapNotNull { (from, entry) -> entry.moved(from.tracks, book.tracks) } + history
        state.history = emptyList()
        // Queued before this returns, so the last pause is saved even when the process ends soon.
        val result = saveToDisk(book, state.listening, whole, state.isPlaying)
        // Results can arrive in any order, and a success handled before an older refusal would lose its history.
        val previous = lastOutcome
        lastOutcome = scope.launch {
            previous?.join()
            val error = try {
                result.await()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            if (started != generation) return@launch
            when (error) {
                null -> {
                    state.isRefused = state.history.isNotEmpty()
                    if (!state.isRefused && state.number == number) unsaved.remove(book.id)
                }
                is BookGone -> unsaved.remove(book.id)
                else -> {
                    Log.e("SavingStore", "The place was not saved", error)
                    state.isRefused = true
                    state.history += whole.map { book to it }
                    if (retry?.isActive != true) retry = scope.launch {
                        delay(RETRY_MS)
                        retryNow()
                    }
                }
            }
            notSaved.value = unsaved.values.any { it.isRefused }
        }
    }
}
