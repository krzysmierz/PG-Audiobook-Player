package pg.audiobook.domain

data class TrackPosition(val track: Int, val offsetMs: Long)

/** Null when a preceding duration is unknown. */
fun globalPosition(durationsMs: List<Long?>, position: TrackPosition): Long? =
    durationsMs.take(position.track).fold(position.offsetMs as Long?) { sum, duration ->
        if (sum == null || duration == null) null else sum + duration
    }

/** Null when the position lies outside the known part of the timeline. */
fun trackPosition(durationsMs: List<Long?>, globalMs: Long): TrackPosition? {
    if (globalMs < 0) return null
    var remaining = globalMs
    durationsMs.forEachIndexed { index, duration ->
        val isLast = index == durationsMs.lastIndex
        if (duration == null || remaining < duration || (isLast && remaining == duration)) {
            return TrackPosition(index, remaining)
        }
        remaining -= duration
    }
    return null
}
