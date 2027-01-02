package pg.audiobook.app

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import pg.audiobook.domain.Book
import pg.audiobook.domain.HistoryEntry
import pg.audiobook.domain.Listening
import pg.audiobook.domain.Track
import pg.audiobook.domain.TrackPosition

class SavingStoreTest {
    private class Write(val book: Book, val listening: Listening, val history: List<HistoryEntry>) {
        val result = CompletableDeferred<Unit>()
        fun refuse() = result.completeExceptionally(IOException("full disk"))
        fun accept() = result.complete(Unit)
    }

    private val writes = mutableListOf<Write>()
    private val book = book(listOf(1, 2))

    private fun book(tracks: List<Long>) =
        Book(1, "Lalka", null, null, null, tracks.map { Track(it, "$it.mp3", 60_000) }, emptyList(), Listening(0))

    private fun TestScope.store() = SavingStore({ book, listening, history, _ ->
        Write(book, listening, history).also { writes += it }.result
    }, { "phone" }, backgroundScope)

    private fun at(offsetMs: Long, track: Int = 0) = TrackPosition(track, offsetMs)
    private fun listening(offsetMs: Long) = Listening(0, at(offsetMs))
    private fun entry(offsetMs: Long) = HistoryEntry("1", at(offsetMs), at(offsetMs), 0)
    private fun SavingStore.save(offsetMs: Long, book: Book = this@SavingStoreTest.book) =
        save(book, listening(offsetMs), listOf(entry(offsetMs)), isPlaying = true)

    private fun TestScope.retry() {
        advanceTimeBy(5_001)
        runCurrent()
    }

    @Test
    fun `two refused saves leave the newer place and both entries of the history`() = runTest {
        val store = store()
        store.save(10)
        store.save(20)
        writes.forEach { it.refuse() }
        runCurrent()
        assertTrue(store.isNotSaved.value)
        assertEquals(at(20), store.withUnsaved(book).listening.place)
        retry()
        assertEquals(3, writes.size)
        assertEquals(at(20), writes.last().listening.place)
        assertEquals(listOf(at(10), at(20)), writes.last().history.map { it.place })
        writes.last().accept()
        runCurrent()
        assertFalse(store.isNotSaved.value)
        assertEquals(book, store.withUnsaved(book))
    }

    @Test
    fun `a refused save never replaces a newer one that succeeded`() = runTest {
        val store = store()
        store.save(10)
        store.save(20)
        writes[0].refuse()
        writes[1].accept()
        runCurrent()
        retry()
        // Only the history of the first one is missing on the disk.
        assertEquals(at(20), writes[2].listening.place)
        assertEquals(listOf(at(10)), writes[2].history.map { it.place })
        writes[2].accept()
        runCurrent()
        assertFalse(store.isNotSaved.value)
    }

    @Test
    fun `a success that arrives before an older refusal does not hide it`() = runTest {
        val store = store()
        store.save(10)
        store.save(20)
        writes[1].accept()
        runCurrent()
        writes[0].refuse()
        runCurrent()
        assertTrue(store.isNotSaved.value)
        retry()
        assertEquals(at(20), writes[2].listening.place)
        assertEquals(listOf(at(10)), writes[2].history.map { it.place })
    }

    @Test
    fun `a success does not hide a repetition that is refused after it`() = runTest {
        val store = store()
        store.save(10)
        store.save(book, listening(20), emptyList(), isPlaying = false)
        writes[0].refuse()
        runCurrent()
        store.retryNow()
        assertEquals(listOf(1, 0, 1), writes.map { it.history.size })
        writes[1].accept()
        runCurrent()
        writes[2].refuse()
        runCurrent()
        assertTrue(store.isNotSaved.value)
        retry()
        assertEquals(at(20), writes[3].listening.place)
        assertEquals(listOf(at(10)), writes[3].history.map { it.place })
        writes[3].accept()
        runCurrent()
        assertFalse(store.isNotSaved.value)
    }

    @Test
    fun `places follow their files when the list has changed`() = runTest {
        val store = store()
        store.save(10)
        writes[0].refuse()
        runCurrent()
        val longer = book(listOf(3, 1, 2))
        assertEquals(at(10, track = 1), store.withUnsaved(longer).listening.place)
        store.save(longer, Listening(0, at(30, track = 1)), emptyList(), isPlaying = false)
        assertEquals(listOf(at(10, track = 1)), writes[1].history.map { it.place })
    }

    @Test
    fun `nothing goes to a library that has replaced the old one`() = runTest {
        val store = store()
        store.save(10)
        writes[0].refuse()
        runCurrent()
        store.save(20)
        store.clear()
        writes[1].refuse()
        retry()
        assertEquals(2, writes.size)
        assertFalse(store.isNotSaved.value)
    }
}
