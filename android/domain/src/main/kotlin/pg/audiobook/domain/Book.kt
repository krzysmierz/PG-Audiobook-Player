package pg.audiobook.domain

/** One file of an edition. [uri] is null when this device has no access to it. */
data class Track(val id: Long, val path: String, val durationMs: Long?, val uri: String? = null)

/** An edition as the player needs it. Places are indexes into [tracks]. */
data class Book(
    val id: Long, val title: String, val author: String?, val narrator: String?, val coverHash: String?, val tracks: List<Track>,
    val embeddedChapters: List<ChapterStart>, val listening: Listening,
) {
    val durationsMs: List<Long?> = tracks.map { it.durationMs }
    val lengthMs: Long? = bookEnd(durationsMs)

    /** Without chapters every file counts as one. */
    val chapters: List<ChapterStart> =
        embeddedChapters.ifEmpty { tracks.mapIndexed { index, track -> ChapterStart(fileTitle(track.path), TrackPosition(index, 0)) } }
    val chapterStarts: List<TrackPosition> = chapters.map { it.place }

    /** Null before the first chapter. */
    fun chapterIndex(place: TrackPosition): Int? = chapterStarts.indexOfLast { it <= place }.takeIf { it >= 0 }
}

/** The same place after the list of files has changed. Null when its file is not in [to]. */
fun TrackPosition.moved(from: List<Track>, to: List<Track>): TrackPosition? {
    val index = to.indexOfFirst { it.id == from[track].id }
    return if (index < 0) null else copy(track = index)
}

fun Listening.moved(from: List<Track>, to: List<Track>): Listening? = copy(
    place = place.moved(from, to) ?: return null, furthest = furthest.moved(from, to) ?: return null, interruption = interruption?.moved(from, to),
)

fun HistoryEntry.moved(from: List<Track>, to: List<Track>): HistoryEntry? =
    copy(place = place.moved(from, to) ?: return null, furthest = furthest.moved(from, to) ?: return null)

/** Shared by both devices. */
data class PlaybackSettings(
    val skipBackMs: Long = 15_000, val skipForwardMs: Long = 15_000, val defaultRatePercent: Int = 100, val rewind: RewindRule = RewindRule(),
)

class FileInfo(val tags: Tags, val chapters: List<FileChapter>, val durationMs: Long?)

/** Reads what a file says about itself. Null when it cannot be read as audio. */
interface TagReader {
    suspend fun read(uri: String): FileInfo?
    suspend fun cover(uri: String): ByteArray?
}
