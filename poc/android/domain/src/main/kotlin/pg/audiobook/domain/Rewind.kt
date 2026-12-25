package pg.audiobook.domain

data class RewindResult(val positionMs: Long, val interruptionMs: Long?)

/**
 * All positions are global milliseconds. [boundaryMs] is the start of the chapter
 * containing the interruption point, or of its file when there are no chapters.
 */
fun resumeAfterPause(positionMs: Long, interruptionMs: Long?, pauseMs: Long, boundaryMs: Long): RewindResult {
    val anchor = interruptionMs?.takeIf { positionMs < it } ?: positionMs
    val target = minOf(positionMs, maxOf(boundaryMs, anchor - rewindMs(pauseMs)))
    return RewindResult(target, anchor.takeIf { target < it })
}

/**
 * Applies [resumeAfterPause] to a book without chapters, where the boundary is a file start.
 * An interruption point that has been reached no longer selects that file. Null when the global position is unknown.
 */
fun resumeInBook(
    durationsMs: List<Long?>, position: TrackPosition, interruptionMs: Long?, pauseMs: Long,
): RewindResult? {
    val global = globalPosition(durationsMs, position) ?: return null
    val pending = interruptionMs?.takeIf { global < it }
    val anchorTrack = pending?.let { trackPosition(durationsMs, it)?.track } ?: position.track
    val boundary = globalPosition(durationsMs, TrackPosition(anchorTrack, 0)) ?: return null
    return resumeAfterPause(global, pending, pauseMs, boundary)
}

private fun rewindMs(pauseMs: Long): Long = when {
    pauseMs <= 30_000 -> 0
    pauseMs < 300_000 -> 3_000
    pauseMs <= 3_600_000 -> 10_000
    else -> 180_000
}
