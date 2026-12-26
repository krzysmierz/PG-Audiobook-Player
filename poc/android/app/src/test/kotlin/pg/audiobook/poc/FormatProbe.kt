package pg.audiobook.poc

import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.extractor.ExtractorsFactory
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
    private val shares = listOf(0.1, 0.37, 0.5, 0.83, 0.97)

    @Test
    fun probe() {
        val folder = System.getenv("POC_SAMPLES")
        assumeTrue(folder != null)
        val tracks = runBlocking { readFolder(context, File(folder!!)) }
        println("| Plik | Długość w aplikacji | Długość z ramek | Żądane>znacznik>treść, nowy ekstraktor | Po odczytaniu pliku | Rozdziały |")
        tracks.forEach { track ->
            val whole = open(track)
            val format = audioFormat(whole).second
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val sizes = remaining(whole)
            // PCM samples are blocks of bytes, compressed ones are frames of a fixed length.
            val mime = format.getString(MediaFormat.KEY_MIME)
            val pcm = mime == "audio/raw"
            // MPEG-2 and 2.5, used below 32 kHz, have half the samples per frame.
            val perFrame = if (mime != "audio/mpeg") 1_024 else if (rate < 32_000) 576 else 1_152
            fun length(samples: List<Int>) =
                (if (pcm) samples.sum() / 2.0 / format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                else samples.size.toDouble() * perFrame) * 1_000 / rate

            val total = length(sizes)
            // A fresh extractor is a seek to a part never read before. The other one has read the whole file.
            val fresh = shares.map { share ->
                val extractor = open(track)
                seek(extractor, total, share, ::length).also { extractor.release() }
            }
            val read = shares.map { seek(whole, total, it, ::length) }
            whole.release()
            println(
                "| ${track.title} | ${track.durationMs} | ${"%.0f".format(total)} | ${fresh.joinToString()} " +
                    "| ${read.joinToString()} | ${chapters(track)} |",
            )
        }
    }

    private fun seek(extractor: MediaExtractorCompat, total: Double, share: Double, length: (List<Int>) -> Double): String {
        val requested = total * share
        extractor.seekTo((requested * 1_000).toLong(), MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
        val stamp = extractor.sampleTime / 1_000.0
        return "%.0f>%.0f>%.0f".format(requested, stamp, total - length(remaining(extractor)))
    }

    private fun open(track: SavedTrack): MediaExtractorCompat {
        val uri = Uri.parse(track.uri)
        // MediaExtractorCompat asks for extractors without the URI, unlike playback.
        val factory = ExtractorsFactory { BookExtractorsFactory(context).createExtractors(uri, emptyMap()) }
        return MediaExtractorCompat(factory, DefaultDataSource.Factory(context)).apply {
            setDataSource(context, uri, null)
            selectTrack(audioFormat(this).first)
        }
    }

    private fun audioFormat(extractor: MediaExtractorCompat): Pair<Int, MediaFormat> =
        (0 until extractor.trackCount).map { it to extractor.getTrackFormat(it) }
            .first { (_, format) -> format.getString(MediaFormat.KEY_MIME)!!.startsWith("audio/") }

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
