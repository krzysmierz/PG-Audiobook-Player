package pg.audiobook.domain

import kotlinx.serialization.Serializable

@Serializable
data class BookDescription(
    val title: String, val author: String? = null, val narrator: String? = null, val language: String? = null, val year: Int? = null,
)

/** A tag counts only when no other file of the book says something else. [name] comes from the folder or the file. */
fun describeBook(name: String, files: List<Tags>): BookDescription {
    fun <T : Any> agreed(field: (Tags) -> T?): T? =
        files.mapNotNull(field).map { @Suppress("UNCHECKED_CAST") (if (it is String) it.trim() as T else it) }
            .filter { it != "" }.distinct().singleOrNull()
    val title = agreed(Tags::album) ?: if (files.size == 1) agreed(Tags::title) else null
    return BookDescription(title ?: name, agreed(Tags::author), agreed(Tags::narrator), agreed(Tags::language), agreed(Tags::year))
}

@Serializable
data class FileChapter(val title: String?, val startMs: Long)

data class ChapterStart(val title: String, val place: TrackPosition)

class ChapterSource(val path: String, val tags: Tags, val chapters: List<FileChapter>)

/**
 * Chapters embedded in the files, or the titles of the files when each has its own. Empty when the files say nothing,
 * and then every file is a part of its own. [unnamed] gives a name to the chapter with this number.
 */
fun chaptersOf(files: List<ChapterSource>, unnamed: (Int) -> String): List<ChapterStart> {
    val titles = files.map { it.tags.title?.trim().orEmpty() }
    val starts = when {
        files.any { it.chapters.isNotEmpty() } -> files.flatMapIndexed { track, file ->
            if (file.chapters.isEmpty()) listOf(titles[track].ifEmpty { fileTitle(file.path) } to TrackPosition(track, 0))
            else file.chapters.sortedBy { it.startMs }.distinctBy { it.startMs }.map { it.title?.trim() to TrackPosition(track, it.startMs) }
        }
        files.size > 1 && "" !in titles && titles.distinct().size == files.size -> titles.mapIndexed { track, title -> title to TrackPosition(track, 0) }
        else -> emptyList()
    }
    return starts.mapIndexed { index, (title, place) -> ChapterStart(title?.ifEmpty { null } ?: unnamed(index + 1), place) }
}
