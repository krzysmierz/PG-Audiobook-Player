package pg.audiobook.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class Side {
    @SerialName("phone") PHONE,
    @SerialName("mac") MAC,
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

/**
 * Reasons in `REFUSED`. [CHECKING] means still recognizing the open files. [FILE_UNAVAILABLE] means that the file is
 * missing or unreadable, or another book is open.
 */
@Serializable
enum class SyncRefusal {
    NO_COPY, COPY_DIFFERS, STORAGE, ACTIVE, STALE, CONFLICT, GRANT_EXPIRED, GRANT_VOID, CHECKING,
    FILE_UNAVAILABLE, NO_OUTPUT, AUDIO_BUSY, LID_CLOSED, NOT_PLAYING, BUSY, TAP_EXPIRED;

    /** The device cannot play even its own place. */
    internal val preventsPlayback get() = this == FILE_UNAVAILABLE || this == NO_OUTPUT || this == AUDIO_BUSY || this == LID_CLOSED
}

enum class CopyMatch { SAME, NO_COPY, COPY_DIFFERS }
enum class GrantCheck { NONE, VALID, EXPIRED, VOID }

/**
 * Null when the receiver of `SYNC_SET` may set the place. [question] covers an open one and changes that need one.
 * While [recognizing] its open files, the receiver cannot tell whether it is playing this very book.
 */
fun syncRefusal(
    recognizing: Boolean, copy: CopyMatch, question: Boolean, playing: Boolean, grant: GrantCheck, basisIsCurrent: Boolean,
): SyncRefusal? = when {
    recognizing -> SyncRefusal.CHECKING
    copy == CopyMatch.NO_COPY -> SyncRefusal.NO_COPY
    copy == CopyMatch.COPY_DIFFERS -> SyncRefusal.COPY_DIFFERS
    question -> SyncRefusal.CONFLICT
    grant == GrantCheck.EXPIRED -> SyncRefusal.GRANT_EXPIRED
    grant == GrantCheck.VOID -> SyncRefusal.GRANT_VOID
    grant == GrantCheck.VALID -> null
    playing -> SyncRefusal.ACTIVE
    else -> SyncRefusal.STALE.takeIf { !basisIsCurrent }
}

/** A shared file under another fingerprint means another copy of the same recording. */
fun Library.match(state: BookState): CopyMatch = when {
    state.book == null -> CopyMatch.COPY_DIFFERS
    books[state.book]?.hashes != null -> CopyMatch.SAME
    state.trackHash != null && books.values.any { it.hashes?.contains(state.trackHash) == true } -> CopyMatch.COPY_DIFFERS
    else -> CopyMatch.NO_COPY
}
