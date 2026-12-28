package pg.audiobook.domain

import kotlinx.serialization.Serializable

@Serializable
data class TrackPosition(val track: Int, val offsetMs: Long) : Comparable<TrackPosition> {
    override fun compareTo(other: TrackPosition) = compareValuesBy(this, other, { it.track }, { it.offsetMs })

    companion object {
        val START = TrackPosition(0, 0)
    }
}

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

/** Global target limited to the known book. Null when the skip would not move the position. */
fun skipTarget(durationsMs: List<Long?>, position: TrackPosition, deltaMs: Long): Long? {
    val global = globalPosition(durationsMs, position) ?: return null
    val limit = bookEnd(durationsMs)?.let { maxOf(it, global) } ?: Long.MAX_VALUE
    return (global + deltaMs).coerceIn(0, limit).takeIf { it != global }
}
