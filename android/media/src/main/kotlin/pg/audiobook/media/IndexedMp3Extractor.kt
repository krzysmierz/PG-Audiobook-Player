package pg.audiobook.media

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.MpegAudioUtil
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.SeekPoint
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp3.Mp3Extractor
import java.io.FileInputStream
import java.io.IOException
import java.nio.channels.FileChannel
import pg.audiobook.domain.Mp3Index
import pg.audiobook.domain.indexMp3

@OptIn(UnstableApi::class)
fun mediaSourceFactory(context: Context) = DefaultMediaSourceFactory(context, BookExtractorsFactory(context))

/** Reads MP3 with the shared frame index and every other format with the default extractors. */
@OptIn(UnstableApi::class)
internal class BookExtractorsFactory(private val context: Context) : ExtractorsFactory {
    private val default = DefaultExtractorsFactory().setMp3ExtractorFlags(Mp3Extractor.FLAG_ENABLE_INDEX_SEEKING)

    override fun createExtractors(): Array<Extractor> = default.createExtractors()

    /** Media3 calls this on a loading thread. */
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        readIndex(uri)?.let { arrayOf(IndexedMp3Extractor(it)) } ?: default.createExtractors(uri, responseHeaders)

    private fun readIndex(uri: Uri): Mp3Index? = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { file ->
            FileInputStream(file.fileDescriptor).channel.use { channel ->
                if (channel.size() > Int.MAX_VALUE) return null
                indexMp3(channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()))
            }
        }
    } catch (e: IOException) {
        null // The default path then reports the unreadable file.
    } catch (e: SecurityException) {
        null
    }
}

/**
 * Media3 assumes a constant bitrate without a Xing table and only interpolates inside one, which moved the content by
 * up to 16 s. Here the time of every sample is its frame number, both after a seek and in continuous playback.
 */
@OptIn(UnstableApi::class)
internal class IndexedMp3Extractor(private val index: Mp3Index) : Extractor {
    private lateinit var track: TrackOutput
    private val header = MpegAudioUtil.Header()
    private val headerBytes = ParsableByteArray(4)
    private var formatSent = false
    private var frame = 0
    private var frameSize = 0
    private var remaining = 0

    override fun sniff(input: ExtractorInput) = true

    override fun init(output: ExtractorOutput) {
        track = output.track(0, C.TRACK_TYPE_AUDIO)
        output.endTracks()
        output.seekMap(object : SeekMap {
            override fun isSeekable() = true

            override fun getDurationUs() = index.frameTimeUs(index.frames)

            override fun getSeekPoints(timeUs: Long): SeekMap.SeekPoints {
                val point = index.seekPoint(timeUs)
                return SeekMap.SeekPoints(SeekPoint(index.frameTimeUs(point.frame), point.offset.toLong()))
            }
        })
    }

    override fun seek(position: Long, timeUs: Long) {
        frame = index.pointAt(position).frame
        remaining = 0
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int {
        if (remaining == 0) {
            if (frame == index.frames) return Extractor.RESULT_END_OF_INPUT
            val run = index.runs.firstOrNull { it.frame == frame }
            if (run != null && run.offset > input.position) {
                seekPosition.position = run.offset.toLong()
                return Extractor.RESULT_SEEK
            }
            if (!startFrame(input)) return Extractor.RESULT_END_OF_INPUT
        }
        val read = track.sampleData(input, remaining, true)
        if (read == C.RESULT_END_OF_INPUT) return Extractor.RESULT_END_OF_INPUT
        remaining -= read
        if (remaining == 0) {
            track.sampleMetadata(index.frameTimeUs(frame), C.BUFFER_FLAG_KEY_FRAME, frameSize, 0, null)
            frame++
        }
        return Extractor.RESULT_CONTINUE
    }

    private fun startFrame(input: ExtractorInput): Boolean {
        input.resetPeekPosition()
        if (!input.peekFully(headerBytes.data, 0, 4, true)) return false
        input.resetPeekPosition()
        headerBytes.position = 0
        // The file changed since it was indexed.
        if (!header.setForHeaderData(headerBytes.readInt())) throw IOException("No MP3 frame at ${input.position}")
        if (!formatSent) {
            track.format(
                Format.Builder()
                    .setSampleMimeType(header.mimeType)
                    .setMaxInputSize(MpegAudioUtil.MAX_FRAME_SIZE_BYTES)
                    .setChannelCount(header.channels)
                    .setSampleRate(header.sampleRate)
                    .build(),
            )
            formatSent = true
        }
        frameSize = header.frameSize
        remaining = frameSize
        return true
    }

    override fun release() = Unit
}
