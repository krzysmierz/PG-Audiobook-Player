package pg.audiobook.domain

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.abs

/** Both devices start here, so listening offline before the first connection does not look like two different cycles. */
const val FIRST_CYCLE = "1"

/** The end of a file can be reported a fraction of a millisecond early, which is not a change made by the user. */
private const val SAME_PLACE_MS = 100
private const val SIGNIFICANT_MS = 60_000
private const val LISTENED_AFTER_JUMP_MS = 30_000
private const val DAY_MS = 24 * 3_600_000L
private const val RESULTS_MS = 7 * DAY_MS

/** Identity of a local copy: SHA-256 of its file hashes in order. Null until every file has been hashed. */
@OptIn(ExperimentalStdlibApi::class)
fun copyFingerprint(hashes: List<String?>): String? {
    if (hashes.isEmpty() || null in hashes) return null
    return MessageDigest.getInstance("SHA-256").digest(hashes.joinToString("\n").encodeToByteArray()).toHexString()
}

/** [anchor] is where the current stretch of listening began. A jump past the furthest progress counts only after 30 s. */
fun furthestProgress(
    furthest: TrackPosition, anchor: TrackPosition, position: TrackPosition, durationsMs: List<Long?>,
): TrackPosition {
    if (position <= furthest) return furthest
    if (anchor <= furthest) return position
    val listened = distanceMs(anchor, position, durationsMs) ?: position.offsetMs
    return if (listened >= LISTENED_AFTER_JUMP_MS) position else furthest
}

private fun distanceMs(a: TrackPosition, b: TrackPosition, durationsMs: List<Long?>): Long? {
    if (a.track == b.track) return abs(b.offsetMs - a.offsetMs)
    return abs((globalPosition(durationsMs, b) ?: return null) - (globalPosition(durationsMs, a) ?: return null))
}

@Serializable
data class HistoryEntry(val cycle: String, val place: TrackPosition, val furthest: TrackPosition, val atMs: Long)

/** What a device saves about one edition. The revision covers the place, the cycle and the furthest progress. */
@Serializable
data class BookRecord(
    val pausedAtMs: Long,
    val place: TrackPosition = TrackPosition.START,
    val furthest: TrackPosition = place,
    val interruption: TrackPosition? = null,
    val cycle: String = FIRST_CYCLE,
    val revision: Revision = Revision(),
    val ratePercent: Int = 100,
    val rateRevision: Revision = Revision(),
    val history: List<HistoryEntry> = emptyList(),
    /** The highest own counter ever used. */
    val spent: Long = 0,
    /** Hashes of the files, once the book has been opened on this device. */
    val hashes: List<String>? = null,
) {
    /** The other device reports places also for books not opened here yet, when the number of files is unknown. */
    fun fits(tracks: Int) =
        (listOfNotNull(place, furthest, interruption) + history.flatMap { listOf(it.place, it.furthest) }).all { it.track < tracks }

    fun move(to: TrackPosition, furthest: TrackPosition, interruption: TrackPosition?, pausedAtMs: Long, by: String): BookRecord {
        val same = copy(interruption = interruption, pausedAtMs = pausedAtMs)
        if (to.track == place.track && abs(to.offsetMs - place.offsetMs) <= SAME_PLACE_MS) return same
        return same.copy(place = to, furthest = furthest).touch(by)
    }

    /**
     * The files of a reopened book are recognized only after a while. [draft] holds what happened to it until then.
     * The saved place stays unless the user picked another one or listened for a minute.
     */
    fun reopened(
        draft: BookRecord, hasChosenPlace: Boolean, hasChosenRate: Boolean, by: String, nowMs: Long, durationsMs: List<Long?>,
    ): BookRecord {
        val saved = if (hasChosenRate) withRate(draft.ratePercent, by) else this
        val listened = distanceMs(TrackPosition.START, draft.place, durationsMs) ?: draft.place.offsetMs
        if (!hasChosenPlace && listened < SIGNIFICANT_MS) return saved
        val far = (distanceMs(place, draft.place, durationsMs) ?: Long.MAX_VALUE) >= SIGNIFICANT_MS
        return (if (far) saved.remembering(nowMs) else saved)
            .move(draft.place, maxOf(furthest, draft.furthest), draft.interruption, draft.pausedAtMs, by)
    }

    /** Marks the current place as a change of its own, for example when it wins over a newer one from the other device. */
    fun touch(by: String): BookRecord {
        val next = maxOf(spent, revision[by]) + 1
        return copy(spent = next, revision = revision.setting(by, next))
    }

    fun withRate(percent: Int, by: String) =
        if (percent == ratePercent) this else copy(ratePercent = percent, rateRevision = rateRevision.setting(by, rateRevision[by] + 1))

    fun startCycle(id: String, by: String, nowMs: Long) = remembering(nowMs).copy(
        cycle = id, place = TrackPosition.START, furthest = TrackPosition.START, interruption = null, pausedAtMs = nowMs,
    ).touch(by)

    /** **Cofnij** returns to the newest place in the history. The current one takes its position there. */
    fun undo(by: String, nowMs: Long): BookRecord {
        val last = history.lastOrNull() ?: return this
        return copy(history = history.dropLast(1)).remembering(nowMs).copy(
            cycle = last.cycle, place = last.place, interruption = null, pausedAtMs = nowMs,
            furthest = if (last.cycle == cycle) maxOf(furthest, last.furthest) else last.furthest,
        ).touch(by)
    }

    /** [joint] marks the result of a conflict, where the losing place always goes to the history. */
    fun adopt(state: BookState, by: String, nowMs: Long, durationsMs: List<Long?>, joint: Boolean = false): BookRecord {
        val remembers = if (joint) !isSamePlace(state) else isFar(state, durationsMs)
        val both = revision.joinedWith(state.revision)
        val taken = (if (remembers) remembering(nowMs) else this).taking(state, nowMs)
            .copy(revision = both, spent = maxOf(spent, both[by]))
        return if (both.comparedTo(state.revision) == Revision.Order.EQUAL) taken else taken.touch(by)
    }

    /** **Synchronizuj** from the other device. */
    fun set(state: BookState, by: String, nowMs: Long): BookRecord =
        (if (isSamePlace(state)) this else remembering(nowMs)).taking(state, nowMs)
            .copy(revision = revision.joinedWith(state.revision)).touch(by)

    /** The source's place, once the sound has started here. The speed of the source holds too, whichever change was newer. */
    fun transferred(state: BookState, by: String, nowMs: Long, durationsMs: List<Long?>): BookRecord {
        val isIndependent = revision.comparedTo(state.revision) == Revision.Order.INDEPENDENT
        val remembers = if (isIndependent) !isSamePlace(state) else isFar(state, durationsMs)
        val moved = (if (remembers) remembering(nowMs) else this).taking(state, nowMs)
            .copy(revision = revision.joinedWith(state.revision)).touch(by)
        return when (rateRevision.comparedTo(state.rateRevision)) {
            Revision.Order.EQUAL, Revision.Order.OLDER -> moved.adoptRate(state)
            Revision.Order.NEWER, Revision.Order.INDEPENDENT -> {
                if (ratePercent == state.ratePercent && rateRevision.comparedTo(state.rateRevision) == Revision.Order.NEWER) return moved
                val both = rateRevision.joinedWith(state.rateRevision)
                moved.copy(ratePercent = state.ratePercent, rateRevision = both.setting(by, both[by] + 1))
            }
        }
    }

    /** Accepts a joint result without leaving the place where this device is listening. */
    fun keepPlace(after: BookState, by: String) = copy(
        furthest = if (after.cycle == cycle) maxOf(furthest, after.furthest) else furthest,
        revision = revision.joinedWith(after.revision),
    ).touch(by)

    fun adoptRate(state: BookState) = copy(ratePercent = state.ratePercent, rateRevision = state.rateRevision)

    private fun taking(state: BookState, nowMs: Long) = copy(
        furthest = if (state.cycle == cycle) maxOf(furthest, state.furthest) else state.furthest,
        cycle = state.cycle, place = state.place, interruption = state.interruption, pausedAtMs = nowMs - state.pausedMs,
    )

    private fun isSamePlace(state: BookState) = cycle == state.cycle && place == state.place

    private fun isFar(state: BookState, durationsMs: List<Long?>): Boolean {
        if (cycle != state.cycle) return true
        return (distanceMs(place, state.place, durationsMs) ?: return true) >= SIGNIFICANT_MS
    }

    private fun remembering(nowMs: Long): BookRecord {
        if (cycle == FIRST_CYCLE && furthest == TrackPosition.START && place == TrackPosition.START) return this
        return copy(history = history.filter { nowMs - it.atMs <= 90 * DAY_MS } + HistoryEntry(cycle, place, furthest, nowMs))
    }
}

/** Everything this device remembers for the other one. */
@Serializable
data class Library(
    val installation: String,
    val books: Map<String, BookRecord> = emptyMap(),
    /** Answers to `SYNC_SET`, so a repeated command cannot run again. */
    val results: Map<String, SyncResult> = emptyMap(),
    /** Transfers received from the other device. */
    val transfers: Map<String, TransferRecord> = emptyMap(),
    /** The own transfer after the pause, until the other device tells whether it plays. */
    val handedOver: String? = null,
) {
    fun with(book: String, record: BookRecord) = copy(books = books + (book to record))

    fun keeping(result: SyncResult, command: String) =
        copy(results = results.filterValues { result.atMs - it.atMs < RESULTS_MS } + (command to result))

    fun keeping(record: TransferRecord, transfer: String) =
        copy(transfers = transfers.filterValues { record.atMs - it.atMs < RESULTS_MS } + (transfer to record))

    /** Counters of the previous installation stay in the revisions, so nothing already exchanged looks new. */
    fun asNewInstallation() =
        copy(installation = UUID.randomUUID().toString(), books = books.mapValues { it.value.copy(spent = 0) }, handedOver = null)
}

@Serializable
data class SyncResult(
    val atMs: Long, val refusal: SyncRefusal? = null, val state: BookState? = null, val grant: String? = null,
)
