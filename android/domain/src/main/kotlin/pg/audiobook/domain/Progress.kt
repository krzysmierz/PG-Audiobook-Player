package pg.audiobook.domain

private const val BIG_JUMP_MS = 5 * 60_000L
private const val LISTENED_AFTER_JUMP_MS = 30_000L

/**
 * What counts as listened in the current cycle (D-07). A jump lands on its own only after the user listens there, and
 * a big one, more than 5 min past the furthest progress, after 30 s without a break or a confirmation.
 */
data class Progress(
    val furthest: TrackPosition,
    /** Where the current stretch of listening began. */
    private val anchor: TrackPosition,
    /** The furthest progress before the first of the jumps not yet followed by 30 s of listening. */
    private val base: TrackPosition? = null,
    val needsConfirmation: Boolean = false,
) {
    fun listen(position: TrackPosition, durationsMs: List<Long?>): Progress {
        if (position <= anchor) return this
        val listened = distanceMs(anchor, position, durationsMs) ?: position.offsetMs
        val isEnough = listened >= LISTENED_AFTER_JUMP_MS
        if (needsConfirmation && !isEnough) return this
        return copy(furthest = maxOf(furthest, position), base = base.takeIf { !isEnough }, needsConfirmation = false)
    }

    /** The other device has listened up to here. */
    fun reaching(place: TrackPosition) = copy(furthest = maxOf(furthest, place))

    /** A pause, also with an automatic rewind, starts the 30 s again. */
    fun resume(position: TrackPosition) = copy(anchor = position)

    fun jump(to: TrackPosition, durationsMs: List<Long?>): Progress {
        val from = base ?: furthest
        if (to <= from) return Progress(furthest, to)
        return Progress(furthest, to, from, (distanceMs(from, to, durationsMs) ?: Long.MAX_VALUE) > BIG_JUMP_MS)
    }

    fun fitted(durationsMs: List<Long?>) =
        copy(furthest = furthest.fitted(durationsMs), anchor = anchor.fitted(durationsMs), base = base?.fitted(durationsMs))

    fun accept(position: TrackPosition) = Progress(maxOf(furthest, position), position)

    companion object {
        /** A place past the furthest progress was left there by a jump. */
        fun restored(furthest: TrackPosition, place: TrackPosition, durationsMs: List<Long?>) =
            Progress(furthest, furthest).jump(place, durationsMs)
    }
}
