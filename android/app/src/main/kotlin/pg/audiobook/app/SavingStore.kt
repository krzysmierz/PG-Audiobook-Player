package pg.audiobook.app

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import pg.audiobook.domain.Book
import pg.audiobook.domain.HistoryEntry
import pg.audiobook.domain.Listening
import pg.audiobook.library.BookGone
import pg.audiobook.library.Library
import pg.audiobook.media.ListeningStore

private const val RETRY_MS = 5_000L

/** Repeats refused saves until they succeed, also for a book that is no longer open. Main thread only. */
class SavingStore(private val library: Library, private val scope: CoroutineScope) : ListeningStore {
    private class Save(val book: Book, val listening: Listening, val history: List<HistoryEntry>, val isPlaying: Boolean)

    /** The newest state of each book with a refused save, together with the history that is not on disk. */
    private val refused = mutableMapOf<Long, Save>()
    private var retry: Job? = null
    private val notSaved = MutableStateFlow(false)

    /** The place lives only in memory. */
    val isNotSaved: StateFlow<Boolean> = notSaved
    override val installation get() = library.installation

    override fun save(book: Book, listening: Listening, history: List<HistoryEntry>, isPlaying: Boolean) =
        write(Save(book, listening, refused.remove(book.id)?.history.orEmpty() + history, isPlaying))

    fun retryNow() {
        retry?.cancel()
        val again = refused.values.toList()
        refused.clear()
        again.forEach(::write)
    }

    private fun write(save: Save) {
        // Queued before this returns, so the last pause is saved even when the process ends soon.
        val result = library.save(save.book, save.listening, save.history, save.isPlaying)
        scope.launch {
            try {
                result.await()
                notSaved.value = refused.isNotEmpty()
            } catch (e: BookGone) {
                notSaved.value = refused.isNotEmpty()
            } catch (e: Exception) {
                Log.e("SavingStore", "The place was not saved", e)
                val newer = refused[save.book.id]
                refused[save.book.id] = Save(
                    save.book, newer?.listening ?: save.listening, save.history + newer?.history.orEmpty(), save.isPlaying,
                )
                notSaved.value = true
                retry?.cancel()
                retry = scope.launch {
                    delay(RETRY_MS)
                    retryNow()
                }
            }
        }
    }
}
