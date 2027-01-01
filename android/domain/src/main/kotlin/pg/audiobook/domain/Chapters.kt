package pg.audiobook.domain

private const val BACK_TO_START_MS = 5_000

/** Chapters are global start times in order, so one can span files. Null before the first chapter or without any. */
fun chapterAt(chapterStartsMs: List<Long>, globalMs: Long): Int? =
    chapterStartsMs.indexOfLast { it <= globalMs }.takeIf { it >= 0 }

/** After more than 5 s of a chapter the first step goes back to its start. */
fun previousChapter(starts: List<TrackPosition>, place: TrackPosition, durationsMs: List<Long?>): TrackPosition {
    val current = starts.indexOfLast { it <= place }
    if (current < 0) return TrackPosition.START
    val listened = distanceMs(starts[current], place, durationsMs) ?: place.offsetMs
    return if (listened > BACK_TO_START_MS) starts[current] else starts.getOrElse(current - 1) { TrackPosition.START }
}

fun nextChapter(starts: List<TrackPosition>, place: TrackPosition): TrackPosition? = starts.firstOrNull { it > place }
