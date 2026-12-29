package pg.audiobook.domain

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * **Przenieś odtwarzanie** as two state machines, one per role. Both devices can take either role.
 * They only decide. Sound, disk, clock and messages belong to the caller, which reports back with events.
 */
sealed interface TransferEffect {
    /** Effects without details. */
    enum class Do(private val text: String) : TransferEffect {
        PREPARE("prepare"),

        /** Pause, save the place with the transfer's ID and send `START`. Answer with `NotSaved` when the disk refuses. */
        HAND_OVER("handOver"),
        CANCEL("cancel"), RESUME("resume"),
        TAKE("take"), WAITING("waiting"), READY("ready"),

        /** Start the sound. Answer with `Grows` once the position really advances. */
        BEGIN("begin"),

        /** Save the new place. Answer with `Saved` or `NotSaved`. */
        KEEP("keep"),
        STARTED("started"), STOP("stop"), FAILED("failed"), INTERRUPTED("interrupted"), CANCELLED("cancelled"),

        /** Save that `PREPARE` with this ID comes too late. */
        ABANDON("abandon"),

        /** Comes after `End`, so the last place of the source is already taken. */
        PLAY_HERE("playHere"),
        CLAIM("claim");

        override fun toString() = text
    }

    data class Refuse(val reason: SyncRefusal) : TransferEffect {
        override fun toString() = "refuse $reason"
    }

    data class End(val end: TransferEnd) : TransferEffect {
        override fun toString() = "end ${end.text}"
    }
}

enum class TransferEnd(internal val text: String) {
    STARTED("started"), REFUSED("refused"), STORAGE("storage"), DISCONNECTED("disconnected"),

    // Source. The first two leave it playing.
    NO_ANSWER("noAnswer"), STOPPED("stopped"), RESUMED("resumed"), NOT_STARTED("notStarted"), INTERRUPTED("interrupted"),

    // Receiver
    EXPIRED("expired"), TAP_EXPIRED("tapExpired"), FAILED("failed"), CANCELLED("cancelled"), PLAYED_HERE("playedHere"),
    CLAIMED("claimed"),
}

class OutgoingTransfer private constructor(
    val id: String, phase: Phase, deadlineMs: Long?, private var isTouched: Boolean,
) {
    enum class Phase { PREPARING, WAITING, HANDED_OVER, OVER }

    sealed interface Event {
        data object Waiting : Event
        data object Ready : Event
        data object NotSaved : Event
        data class Refused(val reason: SyncRefusal?) : Event
        data object Cancelled : Event
        data object Failed : Event
        data object Interrupted : Event
        data object Started : Event

        /** The user stopped this device or opened something else. */
        data object Stopped : Event

        /** Any other action, a lost output, a call or sleep. */
        data object Touched : Event
        data object Disconnected : Event
        data object Connected : Event
        data object Tick : Event
    }

    constructor(id: String, nowMs: Long) : this(id, Phase.PREPARING, nowMs + ANSWER_MS, isTouched = false)

    var phase = phase
        private set

    /** When [Event.Tick] has something to do. */
    var deadlineMs = deadlineMs
        private set
    private var pausedAtMs = 0L

    /** [receiverPlays] covers any sound there, also of another book. */
    fun on(event: Event, nowMs: Long, receiverPlays: Boolean = false): List<TransferEffect> = when (phase) {
        Phase.OVER -> emptyList()
        Phase.PREPARING, Phase.WAITING -> beforePause(event, nowMs)
        Phase.HANDED_OVER -> afterPause(event, receiverPlays, nowMs)
    }

    private fun beforePause(event: Event, nowMs: Long): List<TransferEffect> = when (event) {
        Event.Waiting -> {
            if (phase == Phase.PREPARING) {
                phase = Phase.WAITING
                deadlineMs = nowMs + TAP_MS
            }
            emptyList()
        }
        Event.Ready -> {
            phase = Phase.HANDED_OVER
            pausedAtMs = nowMs
            deadlineMs = nowMs + RESULT_MS
            listOf(TransferEffect.Do.HAND_OVER)
        }
        is Event.Refused, Event.Cancelled -> end(TransferEnd.REFUSED)
        Event.Stopped -> end(TransferEnd.STOPPED, TransferEffect.Do.CANCEL)
        Event.Disconnected -> end(TransferEnd.DISCONNECTED)
        Event.Tick -> if (isDue(nowMs)) end(TransferEnd.NO_ANSWER, TransferEffect.Do.CANCEL) else emptyList()
        else -> emptyList()
    }

    private fun afterPause(event: Event, receiverPlays: Boolean, nowMs: Long): List<TransferEffect> = when (event) {
        Event.Started -> end(TransferEnd.STARTED)
        Event.Interrupted -> end(TransferEnd.INTERRUPTED)
        is Event.Refused, Event.Cancelled, Event.Failed ->
            if (!isTouched && !receiverPlays && nowMs - pausedAtMs <= RESUME_MS) {
                end(TransferEnd.RESUMED, TransferEffect.Do.RESUME)
            } else {
                end(TransferEnd.NOT_STARTED)
            }
        Event.NotSaved -> end(TransferEnd.STORAGE, TransferEffect.Do.CANCEL, TransferEffect.Do.RESUME)
        Event.Stopped, Event.Touched -> {
            isTouched = true
            emptyList()
        }
        Event.Disconnected -> {
            deadlineMs = null
            emptyList()
        }
        Event.Connected -> ask(nowMs)
        Event.Tick -> if (isDue(nowMs)) ask(nowMs) else emptyList()
        Event.Waiting, Event.Ready -> emptyList()
    }

    private fun isDue(nowMs: Long) = nowMs >= (deadlineMs ?: Long.MAX_VALUE)

    private fun ask(nowMs: Long): List<TransferEffect> {
        deadlineMs = nowMs + RESULT_MS
        return listOf(TransferEffect.Do.CANCEL)
    }

    private fun end(end: TransferEnd, vararg first: TransferEffect): List<TransferEffect> {
        phase = Phase.OVER
        deadlineMs = null
        return first.asList() + TransferEffect.End(end)
    }

    companion object {
        private const val ANSWER_MS = 10_000L

        /** The receiver waits 60 s for a tap and may answer a moment later. */
        private const val TAP_MS = 70_000L
        private const val RESULT_MS = 5_000L
        private const val RESUME_MS = 30_000L

        /** After a restart only the result is missing, and nothing may start by itself. */
        fun restored(id: String) = OutgoingTransfer(id, Phase.HANDED_OVER, deadlineMs = null, isTouched = true)
    }
}

class IncomingTransfer private constructor(
    val id: String,
    /** The user started it here, with **Przejmij** or by pressing play. */
    val isTaken: Boolean,
    phase: Phase, deadlineMs: Long?,
) {
    enum class Phase { TAKING, CHECKING, ASKING, READY, STARTING, EXPIRED, OVER }

    sealed interface Event {
        /** The other device refused `TAKE`. */
        data class Refused(val reason: SyncRefusal?) : Event

        /** `PREPARE` has come and this device checks itself. */
        data object Offered : Event
        data class Checked(val refusal: SyncRefusal?, val needsTap: Boolean) : Event
        data class Tapped(val refusal: SyncRefusal?) : Event

        /** `START` with the refusal found just before the sound. */
        data class Start(val refusal: SyncRefusal?) : Event
        data object Grows : Event
        data object Saved : Event
        data object NotSaved : Event
        data object Cancel : Event

        /** A lost output, a call or sleep. */
        data object Disturbed : Event

        /** The user did something else than pressing play again. */
        data object Acted : Event

        /** The user gave up or opened another book. */
        data object Closed : Event
        data object Disconnected : Event
        data object Tick : Event
    }

    var phase = phase
        private set
    var deadlineMs = deadlineMs
        private set
    private var isVoid = false

    /** Another transfer gets `BUSY`, and pressing play starts nothing on its own. */
    val isActive get() = phase != Phase.EXPIRED && phase != Phase.OVER

    fun on(event: Event, nowMs: Long): List<TransferEffect> {
        if (event is Event.Start) return start(event.refusal, nowMs)
        return when (phase) {
            Phase.TAKING -> taking(event, nowMs)
            Phase.CHECKING, Phase.ASKING -> preparing(event, nowMs)
            Phase.READY -> ready(event, nowMs)
            Phase.STARTING -> starting(event, nowMs)
            Phase.EXPIRED, Phase.OVER -> emptyList()
        }
    }

    private fun taking(event: Event, nowMs: Long): List<TransferEffect> = when (event) {
        Event.Offered -> {
            phase = Phase.CHECKING
            deadlineMs = null
            emptyList()
        }
        is Event.Refused ->
            if (event.reason == SyncRefusal.NOT_PLAYING) end(TransferEnd.PLAYED_HERE) + TransferEffect.Do.PLAY_HERE
            else end(TransferEnd.CLAIMED, TransferEffect.Do.CLAIM)
        Event.Tick -> if (isDue(nowMs)) playInstead() else emptyList()
        Event.Disconnected -> playInstead()
        Event.Closed -> end(TransferEnd.CANCELLED, TransferEffect.Do.ABANDON)
        // The sound would otherwise start by itself after waking, or through the speaker.
        Event.Disturbed -> end(TransferEnd.FAILED, TransferEffect.Do.ABANDON)
        else -> emptyList()
    }

    private fun playInstead() = end(TransferEnd.PLAYED_HERE, TransferEffect.Do.ABANDON) + TransferEffect.Do.PLAY_HERE

    private fun preparing(event: Event, nowMs: Long): List<TransferEffect> = when (event) {
        is Event.Checked -> when {
            phase != Phase.CHECKING -> emptyList()
            event.refusal != null -> refuse(event.refusal)
            isTaken || !event.needsTap -> grant(nowMs)
            else -> {
                phase = Phase.ASKING
                deadlineMs = nowMs + TAP_MS
                listOf(TransferEffect.Do.WAITING)
            }
        }
        is Event.Tapped -> when {
            isDue(nowMs) -> tapExpired()
            phase != Phase.ASKING -> emptyList()
            event.refusal != null -> refuse(event.refusal)
            else -> grant(nowMs)
        }
        Event.Tick -> if (isDue(nowMs)) tapExpired() else emptyList()
        Event.Cancel -> end(TransferEnd.CANCELLED, TransferEffect.Do.CANCELLED)
        Event.Closed -> end(TransferEnd.CANCELLED, TransferEffect.Refuse(SyncRefusal.GRANT_VOID))
        // A Mac woken for a transfer from the phone may change its output by itself, so only a start asked for here ends.
        Event.Disturbed ->
            if (isTaken) end(TransferEnd.FAILED, TransferEffect.Refuse(SyncRefusal.GRANT_VOID)) else emptyList()
        Event.Disconnected -> end(TransferEnd.DISCONNECTED)
        else -> emptyList()
    }

    private fun tapExpired() = end(TransferEnd.TAP_EXPIRED, TransferEffect.Refuse(SyncRefusal.TAP_EXPIRED))

    private fun ready(event: Event, nowMs: Long): List<TransferEffect> = when (event) {
        Event.Disturbed, Event.Acted -> {
            isVoid = true
            emptyList()
        }
        Event.Closed -> end(TransferEnd.CANCELLED, TransferEffect.Refuse(SyncRefusal.GRANT_VOID))
        Event.Cancel -> end(TransferEnd.CANCELLED, TransferEffect.Do.CANCELLED)
        Event.Disconnected -> end(TransferEnd.DISCONNECTED)
        Event.Tick -> if (isDue(nowMs)) end(TransferEnd.EXPIRED).also { phase = Phase.EXPIRED } else emptyList()
        else -> emptyList()
    }

    private fun start(refusal: SyncRefusal?, nowMs: Long): List<TransferEffect> {
        val reason = when {
            phase == Phase.STARTING -> return emptyList()
            phase == Phase.EXPIRED -> return listOf(TransferEffect.Refuse(SyncRefusal.GRANT_EXPIRED))
            phase == Phase.OVER -> return listOf(TransferEffect.Refuse(SyncRefusal.GRANT_VOID))
            phase != Phase.READY || isVoid -> SyncRefusal.GRANT_VOID
            isDue(nowMs) -> SyncRefusal.GRANT_EXPIRED
            else -> refusal
        }
        if (reason != null) return end(TransferEnd.REFUSED, TransferEffect.Refuse(reason))
        phase = Phase.STARTING
        deadlineMs = nowMs + START_MS
        return listOf(TransferEffect.Do.BEGIN)
    }

    private fun starting(event: Event, nowMs: Long): List<TransferEffect> = when (event) {
        Event.Grows -> listOf(TransferEffect.Do.KEEP)
        Event.Saved -> end(TransferEnd.STARTED, TransferEffect.Do.STARTED)
        Event.NotSaved -> end(TransferEnd.STORAGE, TransferEffect.Do.STOP, TransferEffect.Do.INTERRUPTED)
        Event.Disturbed -> fail()
        // Resuming the source now would play against the user, who has just asked for silence.
        Event.Acted, Event.Closed -> end(TransferEnd.CANCELLED, TransferEffect.Do.STOP, TransferEffect.Do.INTERRUPTED)
        Event.Tick -> if (isDue(nowMs)) fail() else emptyList()
        else -> emptyList()
    }

    private fun fail() = end(TransferEnd.FAILED, TransferEffect.Do.STOP, TransferEffect.Do.FAILED)

    private fun isDue(nowMs: Long) = nowMs >= (deadlineMs ?: Long.MAX_VALUE)

    private fun grant(nowMs: Long): List<TransferEffect> {
        phase = Phase.READY
        deadlineMs = nowMs + GRANT_MS
        return listOf(TransferEffect.Do.READY)
    }

    /** The user asked for sound here, so a refusal that does not rule it out only pauses the other device. */
    private fun refuse(reason: SyncRefusal): List<TransferEffect> =
        if (isTaken && !reason.preventsPlayback) end(TransferEnd.CLAIMED, TransferEffect.Refuse(reason), TransferEffect.Do.CLAIM)
        else end(TransferEnd.REFUSED, TransferEffect.Refuse(reason))

    private fun end(end: TransferEnd, vararg first: TransferEffect): List<TransferEffect> {
        phase = Phase.OVER
        deadlineMs = null
        return first.asList() + TransferEffect.End(end)
    }

    companion object {
        private const val TAKE_MS = 2_000L
        private const val TAP_MS = 60_000L
        private const val GRANT_MS = 10_000L
        private const val START_MS = 3_000L

        /** A transfer offered by the source. */
        fun offered(id: String) = IncomingTransfer(id, isTaken = false, Phase.CHECKING, deadlineMs = null)

        /** Send `TAKE` right after this. */
        fun taking(id: String, nowMs: Long) = IncomingTransfer(id, isTaken = true, Phase.TAKING, nowMs + TAKE_MS)
    }
}

/** What the receiver remembers about an ID, so repeated and late messages never start sound again. */
@Serializable
data class TransferRecord(val status: Status, val atMs: Long, val refusal: SyncRefusal? = null) {
    @Serializable
    enum class Status {
        @SerialName("starting") STARTING,
        @SerialName("started") STARTED,
        @SerialName("failed") FAILED,
        @SerialName("interrupted") INTERRUPTED,
        @SerialName("refused") REFUSED,
        @SerialName("cancelled") CANCELLED,
    }
}

/**
 * Null when the receiver may take the book. [question] covers an open one and changes that need one. [device] is what
 * the system reports about files, output, lid and calls.
 */
fun prepareRefusal(
    busy: Boolean, recognizing: Boolean, copy: CopyMatch, isOpen: Boolean, question: Boolean, saved: Boolean, device: SyncRefusal?,
): SyncRefusal? = when {
    busy -> SyncRefusal.BUSY
    recognizing -> SyncRefusal.CHECKING
    copy == CopyMatch.NO_COPY -> SyncRefusal.NO_COPY
    copy == CopyMatch.COPY_DIFFERS -> SyncRefusal.COPY_DIFFERS
    !isOpen -> SyncRefusal.FILE_UNAVAILABLE
    question -> SyncRefusal.CONFLICT
    !saved -> SyncRefusal.STORAGE
    else -> device
}
