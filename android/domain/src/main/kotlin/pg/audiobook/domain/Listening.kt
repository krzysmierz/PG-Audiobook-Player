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

    /** **Cofnij** from the history. The entry can be older than the end [finishedAtMs] and the progress [cycleFurthest] of its cycle. */
    fun undo(entry: HistoryEntry, finishedAtMs: Long?, cycleFurthest: TrackPosition?, by: String, nowMs: Long) = copy(
        cycle = entry.cycle, place = entry.place, interruption = null, pausedAtMs = nowMs,
        furthest = maxOf(entry.furthest, (if (entry.cycle == cycle) furthest else cycleFurthest) ?: entry.furthest),
        finishedAtMs = if (entry.cycle == cycle) this.finishedAtMs else finishedAtMs,
    ).touch(by)

    // Changes from the other device

    /** The change belongs to the other device, unless this one has made another since or knows more about the cycle from [past]. */
    fun adopt(state: BookState, past: PastCycle?, by: String, nowMs: Long): Listening {
        val both = revision.joinedWith(state.revision)
        val taken = taking(state, past, nowMs).copy(revision = both, spent = maxOf(spent, both[by]))
        val knowsMore = state.cycle != cycle && (taken.furthest != state.furthest || taken.finishedAtMs != state.finishedAtMs)
        return if (both.comparedTo(state.revision) == Revision.Order.EQUAL && !knowsMore) taken else taken.touch(by)
    }

    /** **Synchronizuj** from the other device. */
    fun set(state: BookState, past: PastCycle?, by: String, nowMs: Long) = taking(state, past, nowMs).copy(revision = revision.joinedWith(state.revision)).touch(by)

    /** Accepts a joint result without leaving the place where this device is listening. */
    fun keepPlace(after: BookState, by: String) = copy(
        furthest = if (after.cycle == cycle) maxOf(furthest, after.furthest) else furthest, revision = revision.joinedWith(after.revision),
    ).touch(by)

    fun adoptRate(state: BookState) = copy(ratePercent = state.ratePercent, rateRevision = state.rateRevision)

    /** A new change that also covers everything in [known]. */
    fun outlasting(known: Revision, by: String) = copy(revision = revision.joinedWith(known)).touch(by)

    fun isSamePlace(state: BookState) = cycle == state.cycle && place == state.place

    /** The other device can go back to a cycle before it has learned how that cycle ended here, in [past]. */
    private fun taking(state: BookState, past: PastCycle?, nowMs: Long) = copy(
        furthest = maxOf(state.furthest, (if (state.cycle == cycle) furthest else past?.furthest) ?: state.furthest), cycle = state.cycle,
        place = state.place, interruption = state.interruption, pausedAtMs = nowMs - state.pausedMs,
        finishedAtMs = state.finishedAtMs ?: past?.finishedAtMs.takeIf { state.cycle != cycle },
    )

    /** Marks the current place as a change of its own. */
    fun touch(by: String): Listening {
        val next = maxOf(spent, revision[by]) + 1
        return copy(spent = next, revision = revision.setting(by, next))
    }
}

private fun TrackPosition.isAlmost(other: TrackPosition) = track == other.track && abs(offsetMs - other.offsetMs) <= SAME_PLACE_MS

/** What this device knows about a cycle other than the current one. */
@Serializable
data class PastCycle(val furthest: TrackPosition, val finishedAtMs: Long? = null)

/** A place that **Cofnij** can return to. */
@Serializable
data class HistoryEntry(val cycle: String, val place: TrackPosition, val furthest: TrackPosition, val atMs: Long)

fun Listening.toHistory(nowMs: Long) = HistoryEntry(cycle, place, furthest, nowMs)

/** Only a move of at least a minute is worth going back to. */
fun isSignificantMove(from: TrackPosition, to: TrackPosition, durationsMs: List<Long?>): Boolean =
    abs(distanceMs(from, to, durationsMs) ?: return true) >= SIGNIFICANT_MS
