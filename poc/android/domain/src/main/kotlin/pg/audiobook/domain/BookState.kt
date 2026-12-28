package pg.audiobook.domain

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable

/** Far beyond any book, pause or counter, and still safe to add up. */
private const val LONGEST_MS = 1L shl 50

/** The body of `STATE`. It never contains file names or paths. */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class BookState(
    /** Fingerprint of the copy, which also stands for the edition until there is a library. Null while files are hashed. */
    val book: String? = null,
    /** Whether this is the book in the player. */
    @EncodeDefault val open: Boolean = false,
    @EncodeDefault val cycle: String = FIRST_CYCLE,
    @EncodeDefault val revision: Revision = Revision(),
    val trackHash: String? = null,
    @EncodeDefault val place: TrackPosition = TrackPosition.START,
    /** Only for diagnostics. The receiver computes its own. */
    val globalMs: Long? = null,
    @EncodeDefault val furthest: TrackPosition = TrackPosition.START,
    val interruption: TrackPosition? = null,
    @EncodeDefault val pausedMs: Long = 0,
    @EncodeDefault val ratePercent: Int = 100,
    @EncodeDefault val rateRevision: Revision = Revision(),
    @EncodeDefault val playing: Boolean = false,
) {
    /** Checks everything a damaged or hostile message could break. [hashes] are the files of the same copy, if known. */
    fun isValid(hashes: List<String>?): Boolean =
        listOfNotNull(place, furthest, interruption).all {
            it.track in 0..<100_000 && it.offsetMs in 0..LONGEST_MS && (hashes == null || it.track < hashes.size)
        } &&
            (hashes == null || trackHash == null || trackHash == hashes[place.track]) &&
            pausedMs in 0..LONGEST_MS && ratePercent in 50..300 &&
            cycle.encodeToByteArray().size in 1..64 && (book == null || book.encodeToByteArray().size == 64) &&
            listOf(revision, rateRevision).all { revision ->
                revision.counters.size <= 100 &&
                    revision.counters.all { it.key.encodeToByteArray().size in 1..64 && it.value in 0..LONGEST_MS }
            }
}

fun BookRecord.toState(
    book: String?, open: Boolean, playing: Boolean, nowMs: Long, durationsMs: List<Long?> = emptyList(),
) = BookState(
    book, open, cycle, revision, hashes?.getOrNull(place.track), place, globalPosition(durationsMs, place), furthest,
    interruption, if (playing) 0 else maxOf(0, nowMs - pausedAtMs), ratePercent, rateRevision, playing,
)
