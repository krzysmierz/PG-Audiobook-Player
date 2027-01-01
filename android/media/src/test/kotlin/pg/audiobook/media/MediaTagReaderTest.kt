package pg.audiobook.media

import android.net.Uri
import java.io.File
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSystemClock
import pg.audiobook.domain.FileChapter
import pg.audiobook.domain.Tags

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaTagReaderTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val reader = MediaTagReader(RuntimeEnvironment.getApplication())

    /** The retriever looks for errors in delayed messages, and the clock of the test stands still by itself. */
    private fun read(file: File) = runBlocking {
        val result = async(Dispatchers.Default) { reader.read(Uri.fromFile(file).toString()) }
        while (!result.isCompleted) {
            ShadowSystemClock.advanceBy(Duration.ofMillis(100))
            yield()
        }
        result.await()
    }

    private fun frame(id: String, body: ByteArray) = id.toByteArray() + size(body.size) + byteArrayOf(0, 0) + body
    private fun text(id: String, value: String) = frame(id, byteArrayOf(3) + value.toByteArray())
    private fun size(size: Int) = byteArrayOf((size shr 21 and 127).toByte(), (size shr 14 and 127).toByte(), (size shr 7 and 127).toByte(), (size and 127).toByte())
    private fun int(value: Int) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    @Test
    fun `an MP3 gives its tags, chapters and picture`() {
        val picture = ByteArray(300) { it.toByte() }
        val tag = text("TALB", "Lalka") + text("TIT2", "Wstęp") + text("TPE1", "Lektor") + text("TPE2", "Bolesław Prus") + text("TCOM", "Jan Nowak") +
            text("TRCK", "3/12") + text("TPOS", "2/4") + text("TLAN", "pol") + text("TDRC", "2005") +
            frame("CHAP", "c1".toByteArray() + 0 + int(0) + int(60_000) + int(-1) + int(-1) + text("TIT2", "Rozdział pierwszy")) +
            frame("CHAP", "c2".toByteArray() + 0 + int(60_000) + int(90_000) + int(-1) + int(-1)) +
            frame("APIC", byteArrayOf(0) + "image/jpeg".toByteArray() + byteArrayOf(0, 3, 0) + picture)
        val file = folder.newFile("a.mp3").apply { writeBytes("ID3".toByteArray() + byteArrayOf(4, 0, 0) + size(tag.size) + tag) }
        val info = assertNotNull(read(file))
        assertEquals(Tags("Wstęp", "Lalka", "Bolesław Prus", "Jan Nowak", 2005, "pol", 2, 3), info.tags)
        assertEquals(listOf(FileChapter("Rozdział pierwszy", 0), FileChapter(null, 60_000)), info.chapters)
        assertNull(info.durationMs)
        assertContentEquals(picture, runBlocking { reader.cover(Uri.fromFile(file).toString()) })
    }

    @Test
    fun `an unreadable file gives nothing`() {
        assertNull(read(folder.newFile("pusty.m4b")))
        assertNull(read(folder.newFile("tekst.wav").apply { writeText("to nie jest dźwięk, tylko dłuższy tekst") }))
    }

    /** Needs the files of `poc/make-samples.sh`. */
    @Test
    fun `an M4B gives its length and chapters`() {
        val samples = File(System.getProperty("samples"))
        assumeTrue(samples.exists())
        val book = assertNotNull(read(samples.resolve("1 rozdziały.m4b")))
        assertEquals(listOf(0L, 100_000L, 200_000L), book.chapters.map { it.startMs })
        assertEquals("Rozdział 1", book.chapters.first().title)
        assertEquals(300_000, book.durationMs)
        assertEquals(300_000, assertNotNull(read(samples.resolve("5 pcm.wav"))).durationMs)
    }
}
