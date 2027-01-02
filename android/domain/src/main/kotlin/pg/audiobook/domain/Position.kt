package pg.audiobook.domain

import kotlinx.serialization.Serializable

@Serializable
data class TrackPosition(val track: Int, val offsetMs: Long) : Comparable<TrackPosition> {
    override fun compareTo(other: TrackPosition) = compareValuesBy(this, other, { it.track }, { it.offsetMs })

    companion object {
        val START = TrackPosition(0, 0)
    }
}

/** A file can turn out shorter once it is read whole, or after another one has taken its place. */
fun TrackPosition.fitted(durationsMs: List<Long?>): TrackPosition =
    copy(offsetMs = minOf(offsetMs, durationsMs.getOrNull(track) ?: return this))

/** Null when a preceding duration is unknown or the position lies outside the track list. */
fun globalPosition(durationsMs: List<Long?>, position: TrackPosition): Long? {
    if (position.track !in durationsMs.indices || position.offsetMs < 0) return null
    return durationsMs.take(position.track).fold(position.offsetMs as Long?) { sum, duration ->
        if (sum == null || duration == null) null else sum + duration
    }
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

/** Null when any duration is unknown. */
fun bookEnd(durationsMs: List<Long?>): Long? =
    durationsMs.lastOrNull()?.let { globalPosition(durationsMs, TrackPosition(durationsMs.lastIndex, it)) }

/** Signed time from [a] to [b]. Null when a file between them has an unknown duration. */
fun distanceMs(a: TrackPosition, b: TrackPosition, durationsMs: List<Long?>): Long? {
    if (b < a) return distanceMs(b, a, durationsMs)?.let { -it }
    var sum = b.offsetMs - a.offsetMs
    for (track in a.track until b.track) sum += durationsMs.getOrNull(track) ?: return null
    return sum
}

/**
 * Walks file by file, so only the crossed files need a known duration, and stops at the start and the end of the book.
 * Null when the skip would not move the position.
 */
fun skipTarget(durationsMs: List<Long?>, position: TrackPosition, deltaMs: Long): TrackPosition? {
    var (track, offset) = position
    offset += deltaMs
    while (offset < 0) {
        val previous = if (track > 0) durationsMs[track - 1] else null
        if (previous == null) {
            offset = 0
        } else {
            track--
            offset += previous
        }
    }
    while (deltaMs > 0) {
        val duration = durationsMs.getOrNull(track) ?: break
        if (offset < duration) break
        if (track == durationsMs.lastIndex) {
            offset = if (track == position.track) minOf(offset, maxOf(duration, position.offsetMs)) else minOf(offset, duration)
            break
        }
        offset -= duration
        track++
    }
    return TrackPosition(track, offset).takeIf { it != position }
}
