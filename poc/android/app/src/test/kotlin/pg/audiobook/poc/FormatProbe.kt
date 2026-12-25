package pg.audiobook.poc

import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.extractor.metadata.Chapter
import androidx.media3.inspector.MediaExtractorCompat
import androidx.media3.inspector.MetadataRetriever
import java.io.File
import java.nio.ByteBuffer
import kotlin.test.Test
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Measurements for the PoC report, not a regression test. Runs only with POC_SAMPLES set to an absolute path of a
 * book folder. Uses the extractors of the app without decoders, so it says nothing about playback on a phone.
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FormatProbe {
    private val context = RuntimeEnvironment.getApplication()

    @Test
    fun probe() {
        val folder = System.getenv("POC_SAMPLES")
        assumeTrue(folder != null)
        val tracks = runBlocking { readFolder(context, File(folder!!)) }
        println("| Plik | Długość w aplikacji | Długość z ramek | Błąd treści po przewinięciu | Rozdziały |")
        tracks.forEach { track ->
            val whole = open(track)
            val format = whole.getTrackFormat(0)
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val sizes = remaining(whole)
            whole.release()
            // PCM samples are blocks of bytes, compressed ones are frames of a fixed length.
            val pcm = format.getString(MediaFormat.KEY_MIME) == "audio/raw"
            val perFrame = if (format.getString(MediaFormat.KEY_MIME) == "audio/mpeg") 1_152 else 1_024
            fun length(samples: List<Int>) =
                (if (pcm) samples.sum() / 2.0 / format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                else samples.size.toDouble() * perFrame) * 1_000 / rate

            val total = length(sizes)
            val errors = listOf(0.1, 0.37, 0.5, 0.83, 0.97).joinToString(" ") { share ->
                val extractor = open(track)
                extractor.seekTo((total * share * 1_000).toLong(), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                val claimed = extractor.sampleTime / 1_000.0
                val actual = total - length(remaining(extractor))
                extractor.release()
                "%.0f".format(actual - claimed)
            }
            println("| ${track.title} | ${track.durationMs} | ${"%.0f".format(total)} | $errors | ${chapters(track)} |")
        }
    }

    private fun open(track: SavedTrack) =
        MediaExtractorCompat(extractorsFactory(), DefaultDataSource.Factory(context)).apply {
            setDataSource(context, android.net.Uri.parse(track.uri), null)
            val audio = (0 until trackCount).first {
                getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith("audio/")
            }
            check(audio == 0)
            selectTrack(audio)
        }

    private fun remaining(extractor: MediaExtractorCompat): List<Int> = buildList {
        val buffer = ByteBuffer.allocate(1 shl 20)
        while (true) {
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) break
            add(size)
            extractor.advance()
        }
    }

    private fun chapters(track: SavedTrack): String =
        MetadataRetriever.Builder(context, MediaItem.fromUri(track.uri))
            .setMediaSourceFactory(mediaSourceFactory(context)).build().use { retriever ->
                val groups = retriever.retrieveTrackGroups().get()
                (0 until groups.length).flatMap { group ->
                    val metadata = groups[group].getFormat(0).metadata
                    (0 until (metadata?.length() ?: 0)).map { metadata!![it] }
                }.filterIsInstance<Chapter>().joinToString { "${it.title?.value} ${it.startTimeMs}" }
            }
}
