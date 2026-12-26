package pg.audiobook.domain

/** Chapters are global start times in order, so one can span files. Null before the first chapter or without any. */
fun chapterAt(chapterStartsMs: List<Long>, globalMs: Long): Int? =
    chapterStartsMs.indexOfLast { it <= globalMs }.takeIf { it >= 0 }
