package pg.audiobook.domain

import kotlin.math.abs
import kotlinx.serialization.Serializable

/** Both devices start here, so listening offline before the first connection does not look like two different cycles. */
const val FIRST_CYCLE = "1"

/** The end of a file can be reported a fraction of a millisecond early, which is not a change made by the user. */
private const val SAME_PLACE_MS = 100
private const val SIGNIFICANT_MS = 60_000

/** The current state of one edition. The revision covers the place, the cycle and the furthest progress. */
@Serializable
data class Listening(
    val pausedAtMs: Long,
    val place: TrackPosition = TrackPosition.START,
    val furthest: TrackPosition = place,
    /** The place before an automatic rewind, until it is reached again. */
    val interruption: TrackPosition? = null,
    val cycle: String = FIRST_CYCLE,
    val finishedAtMs: Long? = null,
    val revision: Revision = Revision(),
    /** The highest own counter ever used. */
    val spent: Long = 0,
    val ratePercent: Int = 100,
    val rateRevision: Revision = Revision(),
) {
    val isUntouched get() = cycle == FIRST_CYCLE && finishedAtMs == null && furthest == TrackPosition.START && place == TrackPosition.START

    fun move(to: TrackPosition, furthest: TrackPosition, interruption: TrackPosition?, pausedAtMs: Long, by: String): Listening {
        val same = copy(interruption = interruption, pausedAtMs = pausedAtMs)
        if (to.isAlmost(place) && furthest.isAlmost(this.furthest)) return same
        return same.copy(place = to, furthest = furthest).touch(by)
    }

    /** Not a change made by the user, so the revision stays. */
    fun fitted(durationsMs: List<Long?>) = copy(
        place = place.fitted(durationsMs), furthest = furthest.fitted(durationsMs), interruption = interruption?.fitted(durationsMs),
    )

    fun withRate(percent: Int, by: String) =
        if (percent == ratePercent) this else copy(ratePercent = percent, rateRevision = rateRevision.setting(by, rateRevision[by] + 1))

    fun startCycle(id: String, by: String, nowMs: Long) = copy(
        cycle = id, place = TrackPosition.START, furthest = TrackPosition.START, interruption = null, pausedAtMs = nowMs,
        finishedAtMs = null,
    ).touch(by)

    fun finish(by: String, nowMs: Long) = if (finishedAtMs != null) this else copy(finishedAtMs = nowMs).touch(by)

    fun unfinish(by: String) = if (finishedAtMs == null) this else copy(finishedAtMs = null).touch(by)

    /** Takes over everything that the user did in another copy of the book. */
    fun replacedWith(other: Listening, by: String) =
        other.copy(revision = revision, spent = spent, ratePercent = ratePercent, rateRevision = rateRevision).touch(by).withRate(other.ratePercent, by)

    private fun touch(by: String): Listening {
        val next = maxOf(spent, revision[by]) + 1
        return copy(spent = next, revision = revision.setting(by, next))
    }
}

private fun TrackPosition.isAlmost(other: TrackPosition) = track == other.track && abs(offsetMs - other.offsetMs) <= SAME_PLACE_MS

/** A place that **Cofnij** can return to. */
data class HistoryEntry(val cycle: String, val place: TrackPosition, val furthest: TrackPosition, val atMs: Long)

fun Listening.toHistory(nowMs: Long) = HistoryEntry(cycle, place, furthest, nowMs)

/** Only a move of at least a minute is worth going back to. */
fun isSignificantMove(from: TrackPosition, to: TrackPosition, durationsMs: List<Long?>): Boolean =
    abs(distanceMs(from, to, durationsMs) ?: return true) >= SIGNIFICANT_MS
