package pg.audiobook.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Far beyond any book, pause or counter, and still safe to add up. */
internal const val LONGEST_MS = 1L shl 50
internal const val MOST_TRACKS = 100_000

/** The body of `STATE`. It never contains file names or paths. */
@Serializable
data class BookState(
    /** Null in the state of a player without a book that the other device could know. */
    val uid: String? = null,
    /** Fingerprint of the files in their order. Places move only between equal ones (D-03). */
    val copy: String? = null,
    /** Whether this is the book in the player. */
    val open: Boolean = false,
    val cycle: String = FIRST_CYCLE,
    val revision: Revision = Revision(),
    val trackHash: String? = null,
    val place: TrackPosition = TrackPosition.START,
    /** Only for diagnostics. The receiver computes its own. */
    val globalMs: Long? = null,
    val furthest: TrackPosition = TrackPosition.START,
    val interruption: TrackPosition? = null,
    val pausedMs: Long = 0,
    val finishedAtMs: Long? = null,
    val ratePercent: Int = 100,
    val rateRevision: Revision = Revision(),
    val playing: Boolean = false,
) {
    /** Checks everything that a damaged or hostile message could break. [hashes] are the files of the same copy, if known. */
    fun isValid(hashes: List<String>?): Boolean =
        listOfNotNull(place, furthest, interruption).all { it.isValid && (hashes == null || it.track < hashes.size) } &&
            (hashes == null || trackHash == null || trackHash == hashes[place.track]) &&
            pausedMs in 0..LONGEST_MS && ratePercent in 50..300 && ratePercent % 5 == 0 && (finishedAtMs ?: 0) in 0..LONGEST_MS &&
            cycle.isValidId && uid.isHashOrNull && copy.isHashOrNull && trackHash.isHashOrNull && revision.isValid && rateRevision.isValid
}

internal val TrackPosition.isValid get() = track in 0..<MOST_TRACKS && offsetMs in 0..LONGEST_MS
internal val String.isValidId get() = encodeToByteArray().size in 1..64
internal val String.isHash get() = length == 64 && all { it in '0'..'9' || it in 'a'..'f' }
internal val String?.isHashOrNull get() = this == null || isHash
internal val Revision.isValid get() = counters.size <= 100 && counters.all { it.key.isValidId && it.value in 0..LONGEST_MS }

@Serializable
enum class Side {
    @SerialName("phone") PHONE,
    @SerialName("mac") MAC;

    val other get() = if (this == PHONE) MAC else PHONE
}

enum class Verdict { MAC, PHONE, MERGE, ASK }

/** Decides between independent changes of the same book. Only the Mac applies the result, the phone looks for [Verdict.ASK]. */
fun judge(mac: BookState, phone: BookState): Verdict = when {
    mac.cycle != phone.cycle -> Verdict.ASK
    mac.furthest == phone.furthest -> if (mac.place == phone.place) Verdict.MERGE else Verdict.ASK
    phone.playing -> Verdict.PHONE
    mac.playing -> Verdict.MAC
    mac.furthest > phone.furthest -> Verdict.MAC
    else -> Verdict.PHONE
}

/** A conflict result waiting for the phone. Its own counter in the phone's revision means that the phone took it. */
@Serializable
data class Proposal(val state: BookState, val winner: Side, val macRevision: Revision, val basis: Revision)

/** Prepares the result of a conflict. The current place stays, only the used counter is remembered. */
fun Listening.propose(winner: Side, phone: BookState, mac: BookState, by: String): Pair<Listening, Proposal> {
    val (won, lost) = if (winner == Side.MAC) mac to phone else phone to mac
    val isSameCycle = mac.cycle == phone.cycle
    val next = maxOf(spent, revision[by], phone.revision[by]) + 1
    val result = won.copy(
        furthest = if (isSameCycle) maxOf(mac.furthest, phone.furthest) else won.furthest,
        // A finished book must not silently become unfinished. The user can still take the end back.
        finishedAtMs = won.finishedAtMs ?: lost.finishedAtMs.takeIf { isSameCycle },
        revision = revision.joinedWith(phone.revision).setting(by, next),
    )
    return copy(spent = next) to Proposal(result, winner, revision, phone.revision)
}

/** Reasons in `REFUSED`. [CHECKING] means that the files of the book are still being read. */
@Serializable
enum class SyncRefusal { NO_COPY, COPY_DIFFERS, STORAGE, ACTIVE, STALE, CONFLICT, BUSY, GRANT_EXPIRED, GRANT_VOID, CHECKING }

enum class CopyMatch { SAME, NO_COPY, COPY_DIFFERS, CHECKING }
enum class GrantCheck { NONE, VALID, EXPIRED, VOID }

/** Null when the receiver of `SYNC_SET` may set the place. [question] covers an open one and changes that need one. */
fun syncRefusal(
    copy: CopyMatch, question: Boolean, playing: Boolean, grant: GrantCheck, basisIsCurrent: Boolean,
): SyncRefusal? = when {
    copy == CopyMatch.NO_COPY -> SyncRefusal.NO_COPY
    copy == CopyMatch.COPY_DIFFERS -> SyncRefusal.COPY_DIFFERS
    copy == CopyMatch.CHECKING -> SyncRefusal.CHECKING
    question -> SyncRefusal.CONFLICT
    grant == GrantCheck.EXPIRED -> SyncRefusal.GRANT_EXPIRED
    grant == GrantCheck.VOID -> SyncRefusal.GRANT_VOID
    grant == GrantCheck.VALID -> null
    playing -> SyncRefusal.ACTIVE
    else -> SyncRefusal.STALE.takeIf { !basisIsCurrent }
}

/** An answer to `SYNC_SET`, kept so that a repeated command cannot run again. */
@Serializable
data class SyncResult(val refusal: SyncRefusal? = null, val state: BookState? = null, val grant: String? = null)

/** An open question of D-08 and, on the Mac, a result waiting for the phone. */
data class Conflict(val question: String? = null, val proposal: Proposal? = null)

/** One edition as synchronization needs it, always with the newest listening, also when the disk does not have it yet. */
data class SyncedBook(
    val uid: String, val copy: String?, val hashes: List<String>, val durationsMs: List<Long?>,
    /** Whether this device holds files of the edition, even if they cannot be reached now. */
    val hasCopy: Boolean, val listening: Listening, val isOpen: Boolean = false, val isPlaying: Boolean = false, val conflict: Conflict? = null,
    /** By their names. */
    val cycles: Map<String, PastCycle> = emptyMap(),
) {
    fun toState(nowMs: Long) = BookState(
        uid, copy, isOpen, listening.cycle, listening.revision, hashes.getOrNull(listening.place.track), listening.place,
        globalPosition(durationsMs, listening.place), listening.furthest, listening.interruption,
        if (isPlaying) 0 else maxOf(0, nowMs - listening.pausedAtMs), listening.finishedAtMs, listening.ratePercent, listening.rateRevision, isPlaying,
    )

    fun matches(state: BookState): CopyMatch = when {
        !hasCopy -> CopyMatch.NO_COPY
        copy == null -> CopyMatch.CHECKING
        copy != state.copy -> CopyMatch.COPY_DIFFERS
        else -> CopyMatch.SAME
    }
}

/** What to save about one book in one transaction. */
data class SyncChange(
    val listening: Listening, val history: List<HistoryEntry> = emptyList(), val conflict: Conflict? = null,
    /** The answer to a command, by its ID. */
    val outcome: Pair<String, SyncResult>? = null,
)

fun BookState.toHistory(nowMs: Long) = HistoryEntry(cycle, place, furthest, nowMs)

/** The place that a joint result takes away, unless nothing has ever happened there. */
fun Listening.losingTo(state: BookState, nowMs: Long): List<HistoryEntry> =
    if (isUntouched || isSamePlace(state)) emptyList() else listOf(toHistory(nowMs))

/** [acknowledges] when this device then holds everything that the other one reported, and [answers] when it knows something more. */
data class PhoneSettlement(val change: SyncChange, val acknowledges: Boolean, val answers: Boolean)

/** The phone's reaction to a state of the Mac with the same files. Independent changes wait for the Mac. */
fun settleOnPhone(mine: SyncedBook, theirs: BookState, me: String, nowMs: Long): PhoneSettlement {
    val own = mine.listening
    val rateOrder = own.rateRevision.comparedTo(theirs.rateRevision)
    val withRate = if (rateOrder == Revision.Order.OLDER) own.adoptRate(theirs) else own
    // Only the Mac joins independent speeds, so it needs the phone's one instead of an acknowledgement.
    val waitsForRate = rateOrder == Revision.Order.INDEPENDENT
    val tellsRate = waitsForRate || rateOrder == Revision.Order.NEWER
    fun settled(next: Listening, acknowledges: Boolean, answers: Boolean) =
        PhoneSettlement(SyncChange(next, conflict = mine.conflict), acknowledges, answers)
    return when (own.revision.comparedTo(theirs.revision)) {
        Revision.Order.EQUAL -> settled(withRate, !waitsForRate, tellsRate)
        Revision.Order.NEWER -> settled(withRate, !waitsForRate, true)
        // Listening here is a change of its own, also before its first periodic save.
        Revision.Order.OLDER -> if (mine.isPlaying) settled(withRate.touch(me), acknowledges = false, answers = true)
        else withRate.adopt(theirs, mine.cycles[theirs.cycle], me, nowMs).let { next ->
            settled(next, !waitsForRate, tellsRate || next.revision.comparedTo(theirs.revision) != Revision.Order.EQUAL)
        }
        Revision.Order.INDEPENDENT -> settled(withRate, acknowledges = false, answers = true)
    }
}

enum class PlayerChange {
    PROGRESS, STARTED, PAUSED,

    /** To another place, cycle or end of the book by the user. */
    MOVED, OPENED, RATE,
}

/** The player as synchronization sees it. Main thread only. */
interface SyncedPlayer {
    val openBook: Book?

    /** With the last saved place. */
    val openListening: Listening?
    val isActive: Boolean
    fun saveNow()
    fun pause()

    /** Shows a listening on its way to the disk. Another place needs a paused player. The result takes it back when the disk refuses. */
    fun take(listening: Listening): () -> Unit

    /** Tells whether the place really grows, which proves that there is sound. */
    suspend fun isAdvancing(): Boolean
}

/** What synchronization needs from the library and the player. Playback itself never waits for it. Main thread only. */
interface SyncedBooks {
    /** Counts the own changes in revisions. */
    val installation: String

    /** The book in the player with its newest place. Null without one, or until its files have been read. */
    suspend fun open(): SyncedBook?

    /** The book in the player at this moment, with an ID of this device for [uidOf]. */
    val openId: Long?
    suspend fun uidOf(id: Long): String?

    /** Also a book that [open] does not know. */
    val isPlaying: Boolean

    suspend fun find(uid: String): SyncedBook?

    /** Those with any change made by the user. */
    suspend fun touched(): List<SyncedBook>

    /**
     * Decides and saves as one step. Null from [edit] changes nothing. `false` when the disk refuses, which also changes
     * nothing. A playing book first saves its current place, unless [asLastSaved].
     */
    suspend fun change(uid: String, asLastSaved: Boolean = false, edit: (SyncedBook) -> SyncChange?): Boolean
    fun pause()

    /** Tells whether the place really grows, which proves that there is sound. */
    suspend fun isAdvancing(): Boolean

    suspend fun outcome(command: String): SyncResult?
    suspend fun keep(command: String, result: SyncResult)

    // The shared data

    /** The last number received from each installation of the other device. */
    suspend fun received(): Map<String, Long>
    /** Null when the disk refuses. */
    suspend fun changedSince(seq: Long): SharedSeries?
    suspend fun copies(): Map<String, Copies>
    suspend fun cover(hash: String): ByteArray?
    suspend fun missingCovers(part: SharedPart): List<String>

    /** `false` when the disk refuses. */
    suspend fun saveCover(hash: String, jpeg: ByteArray): Boolean

    /** `false` when the disk refuses. */
    suspend fun take(part: SharedPart, from: String): Boolean
}
