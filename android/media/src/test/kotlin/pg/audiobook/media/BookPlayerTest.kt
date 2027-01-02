package pg.audiobook.media

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.test.utils.TestExoPlayerBuilder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import pg.audiobook.domain.Book
import pg.audiobook.domain.ChapterStart
import pg.audiobook.domain.HistoryEntry
import pg.audiobook.domain.Listening
import pg.audiobook.domain.Revision
import pg.audiobook.domain.Track
import pg.audiobook.domain.TrackPosition

private const val MINUTE = 60_000L

/** Three silent files of 10, 20 and 15 min. The clock of the player advances as fast as it asks. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class BookPlayerTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val tracks by lazy { listOf(10, 20, 15).mapIndexed { index, minutes -> silence(index + 1L, minutes * 60) } }
    private val saved = mutableListOf<Listening>()
    private val history = mutableListOf<HistoryEntry>()
    private var clock = 1_000_000_000L
    private val players = mutableListOf<BookPlayer>()
    private val store = object : ListeningStore {
        override val installation = "phone"
        override fun save(book: Book, listening: Listening, history: List<HistoryEntry>, isPlaying: Boolean) {
            saved += listening
            this@BookPlayerTest.history += history
        }
    }

    @AfterTest
    fun release() = players.forEach { it.release() }

    private fun at(track: Int, offsetMs: Long) = TrackPosition(track, offsetMs)
    private fun book(place: TrackPosition = at(0, 0), furthest: TrackPosition = place, chapters: List<ChapterStart> = emptyList(), id: Long = 1) =
        Book(id, "Lalka", "Bolesław Prus", null, null, tracks, chapters, Listening(clock, place, furthest))

    private fun open(book: Book): BookPlayer {
        val exo = TestExoPlayerBuilder(RuntimeEnvironment.getApplication())
            .setMediaSourceFactory(mediaSourceFactory(RuntimeEnvironment.getApplication())).build()
        exo.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
        return BookPlayer(exo, store) { clock }.also {
            players += it
            it.open(book, null)
            runUntil { it.playbackState != Player.STATE_BUFFERING }
        }
    }

    private fun BookPlayer.listenFor(ms: Long) {
        val from = place
        play()
        runUntil { place.track != from.track || place.offsetMs >= from.offsetMs + ms }
        pause()
    }

    /** Up to 100 ms is the same place. ExoPlayer corrects its position a little after a pause. */
    private fun assertNear(expected: TrackPosition, actual: TrackPosition) {
        assertEquals(expected.track, actual.track)
        assertTrue(abs(expected.offsetMs - actual.offsetMs) <= 100, "$expected, $actual")
    }

    private fun assertPlace(expected: TrackPosition, player: BookPlayer) = assertEquals(expected, player.place)

    @Test
    fun `resuming goes back once and remembers where the user stopped`() {
        val player = open(book(at(1, 2 * MINUTE)))
        clock += 10 * MINUTE
        player.play()
        assertPlace(at(1, 2 * MINUTE - 10_000), player)
        assertEquals(at(1, 2 * MINUTE), player.state.value.listening!!.interruption)
        player.pause()
        clock += 10 * MINUTE
        player.play()
        assertPlace(at(1, 2 * MINUTE - 10_000), player)
        assertEquals(at(1, 2 * MINUTE), player.state.value.listening!!.furthest)
        assertEquals(emptyList(), history)
    }

    @Test
    fun `a chapter that began in the previous file lets the rewind cross the files`() {
        val chapters = listOf(ChapterStart("I", at(0, 0)), ChapterStart("II", at(0, 9 * MINUTE)))
        val player = open(book(at(1, 5_000), chapters = chapters))
        clock += 2 * 60 * MINUTE
        player.play()
        assertPlace(at(0, 9 * MINUTE), player)
    }

    @Test
    fun `a chosen place is never rewound`() {
        val player = open(book(at(1, 2 * MINUTE)))
        clock += 2 * 60 * MINUTE
        player.jump(at(0, 5 * MINUTE))
        player.play()
        assertPlace(at(0, 5 * MINUTE), player)
    }

    @Test
    fun `skips and chapters cross the files`() {
        val player = open(book(at(0, 10 * MINUTE - 5_000)))
        player.seekForward()
        assertPlace(at(1, 10_000), player)
        player.seekBack()
        assertPlace(at(0, 10 * MINUTE - 5_000), player)
        player.seekToNext()
        assertPlace(at(1, 0), player)
        player.seekToPrevious()
        assertPlace(at(0, 0), player)
        player.jump(at(2, 1_000))
        assertFalse(player.nextChapter())
        assertPlace(at(2, 1_000), player)
    }

    // The other device

    @Test
    fun `a place from the other device is shown without a change of its own`() {
        val player = open(book(at(1, 5 * MINUTE)))
        val theirs = player.state.value.listening!!.copy(place = at(2, 1_000), furthest = at(2, 2_000), ratePercent = 125, revision = Revision(mapOf("mac" to 1)))
        player.take(theirs)
        runUntil { player.playbackState != Player.STATE_BUFFERING }
        player.saveNow()
        assertPlace(at(2, 1_000), player)
        assertEquals(theirs, player.state.value.listening)
        assertFalse(player.isPlaying)
        assertEquals(emptyList(), history)
        player.listenFor(3_000)
        assertNear(at(2, 4_000), player.place)
        assertEquals(1, saved.last().revision["mac"])
    }

    @Test
    fun `a joint result does not interrupt a playing book`() {
        val player = open(book(at(1, 5 * MINUTE)))
        player.play()
        runUntil { player.place.offsetMs > 5 * MINUTE + 2_000 }
        player.saveNow()
        player.take(player.state.value.listening!!.copy(furthest = at(2, MINUTE), revision = Revision(mapOf("mac" to 1, "phone" to 9)), spent = 9))
        assertTrue(player.isPlaying)
        runUntil { player.place.offsetMs > 5 * MINUTE + 4_000 }
        player.pause()
        assertEquals(at(2, MINUTE), saved.last().furthest)
        assertTrue(saved.last().revision["phone"] > 9)
    }

    @Test
    fun `a joint result taken back leaves nothing behind`() {
        val player = open(book(at(1, 5 * MINUTE)))
        val before = player.openListening!!
        player.take(before.copy(furthest = at(2, MINUTE), revision = Revision(mapOf("mac" to 1))))()
        player.saveNow()
        assertEquals(before, player.openListening)
    }

    @Test
    fun `undo returns to a place and leaves the current one in the history`() {
        val player = open(book(at(1, 5 * MINUTE)))
        player.jump(at(0, MINUTE))
        player.undo(history.single(), finishedAtMs = null, cycleFurthest = null)
        assertPlace(at(1, 5 * MINUTE), player)
        assertEquals(listOf(at(1, 5 * MINUTE), at(0, MINUTE)), history.map { it.place })
        assertEquals(at(1, 5 * MINUTE), saved.last().furthest)
    }

    @Test
    fun `only a move of a minute goes to the history`() {
        val player = open(book(at(1, 5 * MINUTE)))
        player.seekBack()
        assertEquals(emptyList(), history)
        player.jump(at(0, 0))
        assertEquals(listOf(at(1, 5 * MINUTE - 15_000)), history.map { it.place })
        assertEquals(at(1, 5 * MINUTE), saved.last().furthest)
    }

    @Test
    fun `a big jump counts after 30 s of listening`() {
        val player = open(book(at(0, MINUTE)))
        player.jump(at(1, 0))
        assertTrue(player.state.value.needsConfirmation)
        player.listenFor(20_000)
        assertEquals(at(0, MINUTE), saved.last().furthest)
        player.listenFor(31_000)
        assertFalse(player.state.value.needsConfirmation)
        assertEquals(1, saved.last().furthest.track)
    }

    @Test
    fun `small jumps add up after a visit to another book`() {
        val player = open(book())
        player.jump(at(0, 3 * MINUTE))
        player.listenFor(1_000)
        val left = book().copy(listening = saved.last())
        player.open(book(id = 2), null)
        player.open(left, null)
        player.skip(3 * MINUTE)
        assertTrue(player.state.value.needsConfirmation)
    }

    @Test
    fun `accepted progress counts at once`() {
        val player = open(book(at(0, MINUTE)))
        player.jump(at(2, 0))
        player.acceptProgress()
        assertEquals(at(2, 0), saved.last().furthest)
        assertFalse(player.state.value.needsConfirmation)
    }

    @Test
    fun `listening to the end finishes the book and play does not start it again`() {
        val player = open(book(at(2, 15 * MINUTE - 3_000)))
        player.play()
        runUntil { player.playbackState == Player.STATE_ENDED }
        assertNotNull(saved.last().finishedAtMs)
        assertNear(at(2, 15 * MINUTE), saved.last().place)
        player.play()
        Util.handlePlayButtonAction(player)
        assertFalse(player.playWhenReady)
        assertPlace(at(2, 15 * MINUTE), player)
    }

    @Test
    fun `the end after a big jump asks instead of finishing`() {
        val player = open(book(at(0, MINUTE)))
        player.jump(at(2, 15 * MINUTE - 10_000))
        player.play()
        runUntil { player.playbackState == Player.STATE_ENDED }
        assertTrue(player.state.value.asksToFinish)
        assertNull(saved.last().finishedAtMs)
        assertEquals(at(0, MINUTE), saved.last().furthest)
        player.finish()
        assertFalse(player.state.value.asksToFinish)
        assertNotNull(saved.last().finishedAtMs)
    }

    @Test
    fun `starting over opens a new cycle and keeps the old place`() {
        val player = open(book(at(2, MINUTE)))
        player.setRate(150)
        player.startOver()
        assertPlace(at(0, 0), player)
        val next = saved.last()
        assertNotEquals("1", next.cycle)
        assertEquals(at(0, 0) to 150, next.furthest to next.ratePercent)
        assertEquals(listOf("1" to at(2, MINUTE)), history.map { it.cycle to it.place })
        player.listenFor(1_000)
        assertEquals(next.cycle, saved.last().cycle)
    }

    @Test
    fun `a missing file stops the book and can be skipped`() {
        File(Uri.parse(tracks[1].uri).path!!).delete()
        val player = open(book(at(0, 10 * MINUTE - 2_000)))
        player.play()
        runUntil { player.state.value.brokenTrack != null }
        assertEquals(1, player.state.value.brokenTrack)
        assertFalse(player.playWhenReady)
        player.skipBrokenTrack()
        runUntil { player.isPlaying }
        assertEquals(2, player.place.track)
        assertNull(player.state.value.brokenTrack)
    }

    @Test
    fun `listening is saved every 5 s`() {
        val player = open(book())
        player.play()
        runUntil { player.place.offsetMs >= 1_000 }
        // The clock of the player is not the one of the main thread, so only the latter decides here.
        repeat(3) {
            saved.clear()
            val before = player.place
            runUntil { player.place.offsetMs > before.offsetMs + 200 }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            assertTrue(saved.last().place > before)
        }
    }

    @Test
    fun `a file added in front does not move the place`() {
        val whole = book()
        val player = open(whole.copy(tracks = tracks.drop(1), listening = Listening(clock, at(0, 3 * MINUTE), at(1, MINUTE))))
        player.open(whole, null)
        assertPlace(at(1, 3 * MINUTE), player)
        assertEquals(at(2, MINUTE), player.state.value.listening!!.furthest)
    }

    @Test
    fun `lengths learned later do not interrupt playback`() {
        val whole = book()
        val player = open(whole.copy(tracks = tracks.map { it.copy(durationMs = null) }))
        player.play()
        runUntil { player.place.offsetMs > 1_000 }
        player.open(whole, null)
        assertTrue(player.isPlaying)
        assertEquals(45 * MINUTE, player.state.value.book!!.lengthMs)
        assertTrue(player.place.offsetMs > 1_000)
    }

    @Test
    fun `a shorter length learned in a pause limits the progress`() {
        val long = at(2, 14 * MINUTE)
        val unread = book(long).let { it.copy(tracks = tracks.map { track -> track.copy(durationMs = null) }) }
        val player = open(unread)
        val revision = player.state.value.listening!!.revision
        player.open(unread.copy(tracks = tracks.dropLast(1) + tracks.last().copy(durationMs = 6 * MINUTE)), null)
        assertPlace(at(2, 6 * MINUTE), player)
        player.saveNow()
        player.finish()
        assertEquals(at(2, 6 * MINUTE) to at(2, 6 * MINUTE), saved.last().let { it.place to it.furthest })
        assertEquals(revision["phone"] + 1, saved.last().revision["phone"])
    }

    @Test
    fun `a place past the end of a shorter file opens at its end`() {
        val player = open(book(at(0, 12 * MINUTE)))
        assertPlace(at(0, 10 * MINUTE), player)
        player.saveNow()
        assertEquals(emptyList(), saved)
    }

    @Test
    fun `every next chapter in the same file is saved at once`() {
        // Many, because the regular save can happen to come at the same moment as one of them.
        val player = open(book(chapters = List(8) { ChapterStart("$it", at(0, it * 1_000L)) }))
        player.play()
        for (chapter in 1..7) {
            runUntil { player.mediaMetadata.artist.toString().toInt() >= chapter }
            // Up to 100 ms is the same place, which is not saved again.
            assertTrue(saved.last().place >= at(0, chapter * 1_000L - 100), "$chapter: ${saved.last().place}")
        }
    }

    @Test
    fun `another book opens at its own place and the previous one is saved`() {
        val player = open(book())
        player.listenFor(4_000)
        val before = player.place
        assertNear(before, saved.last().furthest)
        player.open(book(at(1, MINUTE), id = 2).copy(title = "Faraon"), null)
        assertNear(before, saved.last().place)
        assertPlace(at(1, MINUTE), player)
        assertFalse(player.playWhenReady)
    }

    @Test
    fun `the lock screen shows the chapter`() {
        val player = open(book(chapters = listOf(ChapterStart("Wstęp", at(0, 0)), ChapterStart("Podróż", at(0, 10_000)))))
        assertEquals("Lalka" to "Wstęp", player.mediaMetadata.let { it.title.toString() to it.artist.toString() })
        player.play()
        runUntil { player.mediaMetadata.artist == "Podróż" }
        assertTrue(player.isPlaying && player.place.offsetMs >= 10_000)
    }

    @Test
    fun `after a call the book goes back a little and plays on`() {
        val player = open(book(at(1, 2 * MINUTE)))
        player.play()
        runUntil { player.isPlaying }
        val audio = shadowOf(RuntimeEnvironment.getApplication().getSystemService(Context.AUDIO_SERVICE) as AudioManager)
        runUntil { audio.lastAudioFocusRequest != null }
        val listener = audio.lastAudioFocusRequest.listener
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        runUntil { !player.isPlaying }
        val stopped = player.place
        clock += 10 * MINUTE
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        runUntil { player.isPlaying }
        assertTrue(player.place.offsetMs in stopped.offsetMs - 10_000..stopped.offsetMs - 9_000, "${player.place} po $stopped")

        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT)
        runUntil { !player.isPlaying }
        player.pause()
        listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_GAIN)
        runUntil { player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE }
        assertFalse(player.playWhenReady)
    }

    private fun runUntil(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 20_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Condition not met" }
            shadowOf(Looper.getMainLooper()).runOneTask()
        }
    }

    private fun silence(id: Long, seconds: Int): Track {
        val dataSize = 8_000 * 2 * seconds
        val file = folder.newFile("$id.wav")
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + dataSize).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(dataSize)
        RandomAccessFile(file, "rw").use {
            it.write(header.array())
            it.setLength(44L + dataSize)
        }
        return Track(id, file.name, seconds * 1_000L, Uri.fromFile(file).toString())
    }
}
