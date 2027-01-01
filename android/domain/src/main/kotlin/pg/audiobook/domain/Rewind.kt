package pg.audiobook.domain

import kotlinx.serialization.Serializable

/** How far to go back after a pause. The user can change it on either device. */
@Serializable
data class RewindRule(
    val on: Boolean = true,
    /** For pauses longer than this. */
    val short: Step = Step(30_000, 3_000),
    /** From this pause on. */
    val medium: Step = Step(300_000, 10_000),
    /** For pauses longer than this. */
    val long: Step = Step(3_600_000, 180_000),
) {
    @Serializable
    data class Step(val afterMs: Long, val backMs: Long)

    fun backMs(pauseMs: Long): Long = when {
        !on || pauseMs <= short.afterMs -> 0
        pauseMs > long.afterMs -> long.backMs
        pauseMs >= medium.afterMs -> medium.backMs
        else -> short.backMs
    }
}

data class RewindResult(val positionMs: Long, val interruptionMs: Long?)

/**
 * All positions are global milliseconds. [boundaryMs] is the start of the chapter
 * containing the interruption point, or of its file when there are no chapters.
 */
fun resumeAfterPause(
    positionMs: Long, interruptionMs: Long?, pauseMs: Long, boundaryMs: Long, rule: RewindRule = RewindRule(),
): RewindResult {
    val anchor = interruptionMs?.takeIf { positionMs < it } ?: positionMs
    val target = minOf(positionMs, maxOf(boundaryMs, anchor - rule.backMs(pauseMs)))
    return RewindResult(target, anchor.takeIf { target < it })
}

/**
 * Applies [resumeAfterPause] to a book. The boundary is the chapter start, possibly in an earlier file, or the file
 * start in a book without chapters. An interruption point that has been reached no longer selects the boundary.
 * Null when the global position is unknown.
 */
fun resumeInBook(
    durationsMs: List<Long?>, position: TrackPosition, interruptionMs: Long?, pauseMs: Long,
    chapterStartsMs: List<Long> = emptyList(), rule: RewindRule = RewindRule(),
): RewindResult? {
    val global = globalPosition(durationsMs, position) ?: return null
    val pending = interruptionMs?.takeIf { global < it }
    val boundary = if (chapterStartsMs.isEmpty()) {
        val anchorTrack = pending?.let { trackPosition(durationsMs, it)?.track } ?: position.track
        globalPosition(durationsMs, TrackPosition(anchorTrack, 0)) ?: return null
    } else {
        chapterAt(chapterStartsMs, pending ?: global)?.let { chapterStartsMs[it] } ?: 0
    }
    return resumeAfterPause(global, pending, pauseMs, boundary, rule)
}
