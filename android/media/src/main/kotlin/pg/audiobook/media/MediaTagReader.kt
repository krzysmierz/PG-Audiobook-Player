package pg.audiobook.media

import android.content.Context
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Metadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.metadata.Chapter
import androidx.media3.extractor.metadata.id3.Id3Decoder
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.inspector.MetadataRetriever
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import pg.audiobook.domain.FileChapter
import pg.audiobook.domain.FileInfo
import pg.audiobook.domain.TagReader
import pg.audiobook.domain.Tags

/** One strange file must not stop the whole import. */
private const val LONGEST_READ_MS = 30_000L
private const val LARGEST_ID3 = 32 * 1024 * 1024

@OptIn(UnstableApi::class)
class MediaTagReader(private val context: Context) : TagReader {
    /** What is needed from a file. The length of an MP3 comes later, with its frame index. */
    private class Raw(val entries: List<Metadata.Entry>, val durationMs: Long?)

    override suspend fun read(uri: String): FileInfo? {
        val raw = readRaw(uri, withPictures = false) ?: return null
        val common = common(raw.entries)
        val texts = raw.entries.filterIsInstance<TextInformationFrame>()
        fun own(vararg names: String) = texts.firstOrNull { it.description?.lowercase() in names }?.values?.firstOrNull()
        val chapters = raw.entries.filterIsInstance<Chapter>().filterNot { it.isHidden }
            .map { FileChapter(it.title?.value, it.startTimeMs) }.filter { it.startMs >= 0 }.distinct()
        return FileInfo(
            Tags(
                title = common.title.text(), album = common.albumTitle.text(), author = common.albumArtist.text() ?: common.artist.text(),
                // Audiobooks have no tag of their own for the narrator and use the composer.
                narrator = (own("narrator", "lektor") ?: common.composer).text(), year = common.recordingYear ?: common.releaseYear,
                language = texts.firstOrNull { it.id == "TLAN" }?.values?.firstOrNull().text(), disc = common.discNumber, track = common.trackNumber,
            ),
            chapters, raw.durationMs,
        )
    }

    override suspend fun cover(uri: String): ByteArray? = readRaw(uri, withPictures = true)?.let { common(it.entries).artworkData }

    private fun common(entries: List<Metadata.Entry>): MediaMetadata =
        MediaMetadata.Builder().populateFromMetadata(Metadata(entries)).build()

    private fun CharSequence?.text() = this?.toString()?.trim()?.ifEmpty { null }

    private suspend fun readRaw(uri: String, withPictures: Boolean): Raw? = withContext(Dispatchers.IO) {
        try {
            readMp3(uri, withPictures) ?: withTimeoutOrNull(LONGEST_READ_MS) { readContainer(uri) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (e: Exception) {
            null // A damaged file. The import marks it once it fails to give a length.
        }
    }

    /** Only the ID3 tag at the start. The extractor of the app would index the whole file first. Null for other formats. */
    private fun readMp3(uri: String, withPictures: Boolean): Raw? {
        val stream = context.contentResolver.openInputStream(Uri.parse(uri)) ?: throw IOException("No stream for the document")
        return DataInputStream(stream.buffered()).use { input ->
            val header = ByteArray(Id3Decoder.ID3_HEADER_LENGTH)
            try {
                input.readFully(header)
            } catch (e: EOFException) {
                return null
            }
            if (header[0] == 0xFF.toByte() && header[1].toInt() and 0xE0 == 0xE0) return Raw(emptyList(), null)
            if (header.decodeToString(0, 3) != "ID3") return null
            val size = header.drop(6).fold(0) { sum, byte -> (sum shl 7) or (byte.toInt() and 0x7F) }
            if (size > LARGEST_ID3) return Raw(emptyList(), null)
            val tag = header.copyOf(header.size + size)
            input.readFully(tag, header.size, size)
            val decoder = if (withPictures) Id3Decoder() else Id3Decoder(Id3Decoder.NO_ARTWORK_PREDICATE)
            Raw(decoder.decode(tag, tag.size)?.entries().orEmpty(), null)
        }
    }

    private suspend fun readContainer(uri: String): Raw = MetadataRetriever.Builder(context, MediaItem.fromUri(uri)).build().use { retriever ->
        val groups = retriever.retrieveTrackGroups().await()
        val entries = (0 until groups.length).flatMap { groups[it].getFormat(0).metadata?.entries().orEmpty() }
        val durationUs = retriever.retrieveDurationUs().await()
        Raw(entries, if (durationUs == C.TIME_UNSET) null else (durationUs + 500) / 1000)
    }

    private fun Metadata.entries() = List(length()) { get(it) }
}
