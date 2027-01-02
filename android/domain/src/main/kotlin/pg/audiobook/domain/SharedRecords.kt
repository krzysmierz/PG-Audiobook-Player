package pg.audiobook.domain

import kotlinx.serialization.Serializable

/*
 * Everything that both devices keep about the library, apart from the current places, which travel in `STATE`.
 * Files are named by their hashes, never by paths.
 */

/** A place in the file with [hash]. The same file can be in a book twice, and then [track] tells which one it is. */
@Serializable
data class SharedPlace(val track: Int, val hash: String, val offsetMs: Long) {
    /** Null when this device does not know the file. */
    fun trackIn(hashes: List<String?>): Int? =
        if (hashes.getOrNull(track) == hash) track else hashes.indexOf(hash).takeIf { it >= 0 }

    val isValid get() = TrackPosition(track, offsetMs).isValid && hash.isHash
}

@Serializable
data class SharedTrack(val hash: String, val size: Long, val durationMs: Long? = null, val durationSource: String? = null) {
    val isValid
        get() = hash.isHash && size in 0..LONGEST_MS && (durationMs ?: 0) in 0..LONGEST_MS &&
            (if (durationMs == null) durationSource == null else durationSource in setOf("mp3_frames", "container", "decoder"))
}

@Serializable
data class SharedChapter(val key: String, val title: String, val place: SharedPlace)

@Serializable
enum class Copies { NONE, PARTIAL, COMPLETE }

/** Data read from the files. [hasCopy] when they are on the sending device. [listening] tells whether a removal covers what has been heard. */
@Serializable
data class SharedEdition(
    val uid: String, val tracks: List<SharedTrack>, val tracksRevision: Revision = Revision(), val addedAtMs: Long, val title: String,
    val author: String? = null, val narrator: String? = null, val language: String? = null, val year: Int? = null, val series: String? = null,
    val seriesHundredths: Int? = null, val cover: String? = null, val chapters: List<SharedChapter> = emptyList(), val hasCopy: Boolean = false,
    val listening: Revision = Revision(),
)

@Serializable
data class SharedOverride(val uid: String, val field: String, val value: String? = null, val revision: Revision)

@Serializable
data class SharedChapterEdit(
    val uid: String, val key: String, val title: String, val place: SharedPlace, val isDeleted: Boolean = false, val revision: Revision,
)

/** A cycle that is not the current one. */
@Serializable
data class SharedCycle(val uid: String, val id: String, val startedAtMs: Long? = null, val finishedAtMs: Long? = null, val furthest: SharedPlace)

@Serializable
data class SharedHistory(
    val uid: String, val id: String, val cycle: String, val place: SharedPlace, val furthest: SharedPlace, val atMs: Long, val isUndone: Boolean = false,
)

@Serializable
data class SharedSetting(val name: String, val value: String, val revision: Revision)

@Serializable
data class SharedRemoval(val uid: String, val title: String, val revision: Revision, val removedAtMs: Long)

/** One `SHARED` message. Only the last of a series has [seq], the number to remember as received. The series holds the changes after [since]. */
@Serializable
data class SharedPart(
    val editions: List<SharedEdition> = emptyList(), val overrides: List<SharedOverride> = emptyList(),
    val chapters: List<SharedChapterEdit> = emptyList(), val cycles: List<SharedCycle> = emptyList(),
    val history: List<SharedHistory> = emptyList(), val settings: List<SharedSetting> = emptyList(),
    val removals: List<SharedRemoval> = emptyList(),
    /** Which files the sender can play now, by edition. The first series of a connection names all that it has. */
    val copies: Map<String, Copies> = emptyMap(), val areCopiesComplete: Boolean = false, val since: Long = 0, val seq: Long? = null,
) {
    /** Everything that a damaged or hostile message could break in the database or on the screen. */
    val isValid: Boolean
        get() = (seq ?: 0) in 0..LONGEST_MS && since in -LONGEST_MS..LONGEST_MS && editions.all { it.isValid } &&
            overrides.all { it.uid.isHash && it.isValid && it.revision.isValid } &&
            chapters.all { it.uid.isHash && it.key.isValidId && it.title.isText && it.place.isValid && it.revision.isValid } &&
            cycles.all { it.uid.isHash && it.id.isValidId && it.furthest.isValid && it.startedAtMs.isTime && it.finishedAtMs.isTime } &&
            history.all { it.uid.isHash && it.id.isValidId && it.cycle.isValidId && it.place.isValid && it.furthest.isValid && it.atMs.isTime } &&
            settings.all { it.name.isValidId && it.value.length <= 1_000 && it.revision.isValid } &&
            removals.all { it.uid.isHash && it.title.isText && it.revision.isValid && it.removedAtMs.isTime } &&
            copies.keys.all { it.isHash }

    /** Pictures that the receiver needs before it can save this part. */
    val covers: Set<String>
        get() = editions.mapNotNullTo(mutableSetOf()) { it.cover } + overrides.filter { it.field == "cover" }.mapNotNull { it.value }
}

/** Everything that the other device has not received yet, in portions. [seq] is the number of the last change in them. */
class SharedSeries(val parts: List<SharedPart>, val seq: Long) {
    val isEmpty get() = parts.size == 1 && parts.single() == SharedPart(since = parts.single().since, seq = seq)
}

private val String.isText get() = length <= 2_000
private val Long?.isTime get() = (this ?: 0) in 0..LONGEST_MS

private val SharedEdition.isValid: Boolean
    get() = uid.isHash && tracks.size in 1..MOST_TRACKS && tracks.all { it.isValid } && tracksRevision.isValid && listening.isValid &&
        addedAtMs.isTime && title.isText && listOf(author, narrator, language, series).all { it == null || it.isText } && cover.isHashOrNull &&
        (seriesHundredths ?: 0) >= 0 && chapters.all { it.key.isValidId && it.title.isText && it.place.isValid }

private val SharedOverride.isValid: Boolean
    get() = when (field) {
        "title", "author", "series" -> value == null || value.isText
        "series_hundredths" -> value == null || (value.toIntOrNull() ?: -1) >= 0
        "cover", "linked" -> value.isHashOrNull
        "shelved" -> value == null || value == "0" || value == "1"
        else -> false
    }

enum class RecordChange { KEEP, TAKE, JOIN }

/** [TAKE][RecordChange.TAKE] the value of the other device or keep the own one, in both cases with [revision]. */
data class RecordSettlement(val change: RecordChange, val revision: Revision)

/**
 * What to do with a record from the other device. Independent changes are settled by the Mac alone, where the value of the
 * phone holds, except that an edited chapter survives its removal.
 */
fun settleRecord(
    mine: Revision?, theirs: Revision, side: Side, me: String, mineDeleted: Boolean = false, theirsDeleted: Boolean = false,
): RecordSettlement {
    if (mine == null) return RecordSettlement(RecordChange.TAKE, theirs)
    return when (mine.comparedTo(theirs)) {
        Revision.Order.EQUAL, Revision.Order.NEWER -> RecordSettlement(RecordChange.KEEP, mine)
        Revision.Order.OLDER -> RecordSettlement(RecordChange.TAKE, theirs)
        Revision.Order.INDEPENDENT -> if (side == Side.PHONE) RecordSettlement(RecordChange.KEEP, mine) else {
            val joined = mine.joinedWith(theirs)
            val change = if (theirsDeleted && !mineDeleted) RecordChange.JOIN else RecordChange.TAKE
            RecordSettlement(change, joined.setting(me, joined[me] + 1))
        }
    }
}

/** Null keeps the own order. Automatic imports can order the same files in two ways without any revision. */
fun settleOrder(mine: List<String?>, mineRevision: Revision, theirs: List<String>, theirsRevision: Revision, side: Side, me: String): RecordSettlement? {
    if (null in mine || mine.filterNotNull().sorted() != theirs.sorted()) return null
    val isSame = mine == theirs
    if (!isSame && mineRevision.comparedTo(theirsRevision) == Revision.Order.EQUAL) {
        if (side == Side.PHONE) return null
        return RecordSettlement(RecordChange.TAKE, mineRevision.setting(me, mineRevision[me] + 1))
    }
    return settleRecord(mineRevision, theirsRevision, side, me).takeIf { it.change != RecordChange.KEEP }
}

/** A removal holds only for a device that has no files of the book and has not listened since. */
fun removes(removal: Revision, listening: Revision, hasCopy: Boolean): Boolean =
    !hasCopy && listening.comparedTo(removal).let { it == Revision.Order.OLDER || it == Revision.Order.EQUAL }
