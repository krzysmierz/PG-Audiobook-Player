package pg.audiobook.link

import pg.audiobook.domain.BookState
import pg.audiobook.domain.IncomingTransfer
import pg.audiobook.domain.OutgoingTransfer
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.SyncedPlayer
import pg.audiobook.domain.TransferEffect
import pg.audiobook.domain.TransferEnd
import pg.audiobook.domain.TransferRecord
import pg.audiobook.domain.TransferRecord.Status
import pg.audiobook.domain.match
import pg.audiobook.domain.prepareRefusal
import java.util.UUID
import pg.audiobook.domain.IncomingTransfer.Event as In
import pg.audiobook.domain.OutgoingTransfer.Event as Out

/**
 * The phone side of POC-05, in both roles. [OutgoingTransfer] and [IncomingTransfer] decide, this class carries it out.
 * Main thread only.
 */
class PhoneTransfer internal constructor(
    private val sync: PhoneSync,
    private val player: SyncedPlayer,
    private val clockMs: () -> Long,
    private val after: (delayMs: Long, action: () -> Unit) -> Unit,
    private val onViewChanged: (View) -> Unit,
) {
    enum class Progress {
        PREPARING, WAITING_FOR_TAP, STARTING_THERE,

        /** The phone is paused and does not know yet whether the Mac plays. */
        UNRESOLVED,
        TAKING, STARTING_HERE,

        /** The Mac waits until the user touches the notification or the button. */
        ASKING,
    }

    /** The last outcome worth telling the user. */
    sealed interface Notice {
        data object StartedThere : Notice
        data object StartedHere : Notice
        data object PausedForMac : Notice

        /** The Mac cannot take the book, and the phone plays on. */
        data class Refused(val reason: SyncRefusal?) : Notice
        data object NoAnswer : Notice
        data object Disconnected : Notice

        /** The Mac did not start, so the phone plays again. */
        data class Resumed(val reason: SyncRefusal?) : Notice
        data class NotStarted(val reason: SyncRefusal?) : Notice

        /** The Mac may have played for a moment. */
        data object Interrupted : Notice
        data object Storage : Notice

        /** Taking over did not succeed here. */
        data class FailedHere(val reason: SyncRefusal?) : Notice

        /** The Mac refused to pause. */
        data class NotReleased(val reason: SyncRefusal?) : Notice
    }

    data class View(val progress: Progress? = null, val notice: Notice? = null)

    private class Claim(val id: String, val deadlineMs: Long)

    private var view = View()
        set(value) {
            if (field == value) return
            field = value
            onViewChanged(value)
        }

    private var send: ((LinkMessage) -> Unit)? = null
    private var outgoing: OutgoingTransfer? = null

    /** The book and cycle being handed over. Null after a restart. */
    private var source: BookState? = null
    private var reason: SyncRefusal? = null
    private var hasAsked = false
    private var incoming: IncomingTransfer? = null

    /** The newest state of the source in [incoming]. */
    private var offer: BookState? = null
    private var grant: String? = null

    /** The `START` whose last checks are running. */
    private var starting: String? = null
    private var claim: Claim? = null
    private var timer = 0

    /** The next start is not an action of the user. */
    private var expectsStart = false
    internal var precedesExchange = false
        private set

    val isActive get() = outgoing != null || incoming?.isActive == true || claim != null

    // Actions

    /** **Przenieś na Maca** */
    fun handOver() {
        if (send == null || isActive || !player.isActive) return
        notify(null)
        prepare(UUID.randomUUID().toString())?.let {
            notify(if (it == SyncRefusal.STORAGE) Notice.Storage else Notice.Refused(it))
        }
        update()
    }

    /** **Przejmij z Maca**, the same as pressing play while the Mac plays. */
    fun takeOver() {
        if (!player.isActive && !playRequested()) player.startListening()
    }

    /** The user touched the notification with this [id], or the button that replaces it when the app is open. */
    fun tapped(id: String? = incoming?.id) {
        val state = offer
        if (id == null || incoming?.id != id || incoming?.phase != IncomingTransfer.Phase.ASKING || state == null) return
        check(state, player.capture()) { refusal ->
            if (incoming?.id == id) feed(In.Tapped(refusal))
            update()
        }
    }

    /** The transfer that waits in [Progress.ASKING]. */
    val askingId get() = incoming?.takeIf { it.phase == IncomingTransfer.Phase.ASKING }?.id

    fun cancel() {
        claim = null
        feed(Out.Stopped)
        feed(In.Closed)
        update()
    }

    /** `true` when the start waits for the Mac. */
    internal fun playRequested(): Boolean {
        if (send == null) return false
        if (askingId != null) {
            tapped()
            return true
        }
        if (claim != null || incoming?.isActive == true) return true
        val mac = sync.view.mac
        // The user may start again before the result is known.
        if (outgoing != null || mac == null || !mac.playing) return false
        if (sync.isBusy) {
            notify(Notice.FailedHere(SyncRefusal.BUSY))
            return true
        }
        notify(null)
        val book = player.openBook
        if (book != null && mac.book == book && player.capture()) {
            val taken = IncomingTransfer.taking(UUID.randomUUID().toString(), clockMs())
            incoming = taken
            offer = mac
            send("TAKE", taken.id, LinkBody(state = sync.stateOf(book)))
        } else {
            sendClaim()
        }
        update()
        return true
    }

    // Connection

    /** `true` when a transfer has to be resolved before the states are exchanged. */
    internal fun connected(send: (LinkMessage) -> Unit): Boolean {
        this.send = send
        if (outgoing == null) outgoing = player.library.handedOver?.let(OutgoingTransfer::restored)
        precedesExchange = outgoing != null
        feed(Out.Connected)
        update()
        return precedesExchange
    }

    internal fun disconnected() {
        send = null
        precedesExchange = false
        feed(Out.Disconnected)
        feed(In.Disconnected)
        if (claim != null) playHere()
        update()
    }

    /** A start without its result ends too, because nothing of this pair may change the place any more. */
    internal fun unpaired() {
        send = null
        claim = null
        feed(Out.Disconnected)
        feed(In.Closed)
        outgoing = null
        precedesExchange = false
        forgetHandedOver()
        update()
    }

    /** Whether the states of this book wait for the end of a transfer. */
    internal fun holds(book: String) = precedesExchange || (outgoing != null && source?.book == book) ||
        (incoming?.isActive == true && offer?.book == book)

    internal fun playerChanged(change: PlayerChange) {
        if (change == PlayerChange.STARTED && expectsStart) {
            expectsStart = false
            return
        }
        if (change == PlayerChange.STARTED || change == PlayerChange.MOVED || change == PlayerChange.OPENED) notify(null)
        val isPaused = outgoing?.phase == OutgoingTransfer.Phase.HANDED_OVER
        when (change) {
            PlayerChange.OPENED -> feed(Out.Stopped)
            // The pause that hands the book over is not an action of the user.
            PlayerChange.PAUSED -> if (!isPaused) feed(Out.Stopped)
            PlayerChange.MOVED -> feed(if (!isPaused && player.openRecord?.cycle != source?.cycle) Out.Stopped else Out.Touched)
            PlayerChange.STARTED, PlayerChange.RATE, PlayerChange.DISTURBED -> feed(Out.Touched)
            PlayerChange.PROGRESS, PlayerChange.RECOGNIZED -> Unit
        }
        when (change) {
            PlayerChange.OPENED -> feed(In.Closed)
            PlayerChange.STARTED, PlayerChange.PAUSED, PlayerChange.MOVED, PlayerChange.RATE -> feed(In.Acted)
            PlayerChange.DISTURBED -> feed(In.Disturbed)
            PlayerChange.PROGRESS, PlayerChange.RECOGNIZED -> Unit
        }
        if (change == PlayerChange.DISTURBED && claim != null) {
            claim = null
            notify(Notice.FailedHere(null))
        }
        update()
    }

    private fun tick() {
        feed(Out.Tick)
        feed(In.Tick)
        if (clockMs() >= (claim?.deadlineMs ?: Long.MAX_VALUE)) playHere()
        update()
    }

    // Messages

    /** `null` when the message is not about a transfer, `false` when it is damaged. */
    internal fun handle(message: LinkMessage): Boolean? = dispatch(message).also { update() }

    private fun dispatch(message: LinkMessage): Boolean? {
        val state = message.body.state
        if (message.type == "CLAIM") {
            claimed(message.id)
            return true
        }
        if (message.type == "RELEASED" || message.type == "REFUSED") {
            if (claim != null && claim?.id == message.re) {
                released(message)
                return true
            }
            if (message.type == "RELEASED") return true
            if (message.body.transfer == null) return null
        } else if (message.type !in TYPES) {
            return null
        }
        val id = message.body.transfer?.takeIf { it.encodeToByteArray().size in 1..64 } ?: return false
        when (message.type) {
            "TAKE" -> taken(id, state ?: return false)
            "PREPARE" -> offered(id, state?.takeIf { it.book != null } ?: return false)
            "START" -> start(id, state?.takeIf { it.book != null } ?: return false, message.body.grant ?: return false)
            "CANCEL" -> cancelled(id)
            else -> answered(id, message)
        }
        return true
    }

    // Source

    /** Null when `PREPARE` has been sent. */
    private fun prepare(id: String): SyncRefusal? {
        val book = player.openBook ?: return SyncRefusal.CHECKING
        if (sync.isBusy) return SyncRefusal.BUSY
        if (!player.capture()) return SyncRefusal.STORAGE
        val state = sync.stateOf(book)
        source = state
        reason = null
        hasAsked = false
        outgoing = OutgoingTransfer(id, clockMs())
        send("PREPARE", id, LinkBody(state = state))
        return null
    }

    private fun taken(id: String, theirs: BookState) {
        if (outgoing?.id == id) return
        val refusal = when {
            // When both take over at once, the phone goes first.
            isActive -> SyncRefusal.BUSY
            !player.isActive -> SyncRefusal.NOT_PLAYING
            player.openBook != null && theirs.book != player.openBook -> SyncRefusal.COPY_DIFFERS
            else -> prepare(id)
        }
        if (refusal == null) notify(null) else refuse(id, refusal)
    }

    private fun answered(id: String, message: LinkMessage) {
        val state = message.body.state
        val refusal = message.body.reason?.let { name -> SyncRefusal.entries.find { it.name == name } }
        if (incoming?.id == id && message.type == "REFUSED") return feed(In.Refused(refusal))
        if (outgoing?.id != id) return
        if (message.type != "STARTED") state?.let(sync::remember)
        val plays = state?.playing == true
        // The paused player gets no news about audio focus, so resuming could silence another app.
        if (outgoing?.phase == OutgoingTransfer.Phase.HANDED_OVER && player.hasOtherSound) feed(Out.Touched)
        when (message.type) {
            "WAITING" -> feed(Out.Waiting)
            "READY" -> {
                grant = message.body.grant
                val isSame = player.isActive && player.openBook == source?.book && player.openRecord?.cycle == source?.cycle
                feed(if (isSame) Out.Ready else Out.Stopped)
            }
            "REFUSED" -> {
                reason = refusal
                feed(Out.Refused(refusal), plays)
            }
            "CANCELLED" -> feed(Out.Cancelled, plays)
            "FAILED" -> feed(if (message.body.reason == INTERRUPTED) Out.Interrupted else Out.Failed, plays)
            "STARTED" -> {
                feed(Out.Started)
                // A one-sided change of the Mac, unless the user has moved on here.
                state?.let(sync::received)
            }
        }
    }

    private fun feed(event: Out, receiverPlays: Boolean = false) {
        val transfer = outgoing ?: return
        for (effect in transfer.on(event, clockMs(), receiverPlays)) {
            when (effect) {
                TransferEffect.Do.HAND_OVER -> pauseAndStart(transfer.id)
                TransferEffect.Do.CANCEL -> {
                    hasAsked = true
                    send("CANCEL", transfer.id, LinkBody())
                }
                TransferEffect.Do.RESUME -> playHere()
                is TransferEffect.End -> sourceEnded(effect.end)
                else -> Unit
            }
        }
    }

    private fun pauseAndStart(id: String) {
        player.pauseForSync()
        if (!player.capture() || !player.commit { it.copy(handedOver = id) }) return feed(Out.NotSaved)
        send("START", id, LinkBody(state = sync.stateOf(source?.book), grant = grant))
    }

    private fun sourceEnded(end: TransferEnd) {
        val book = source?.book
        forgetHandedOver()
        outgoing = null
        source = null
        notify(
            when (end) {
                TransferEnd.STARTED -> Notice.StartedThere
                TransferEnd.REFUSED -> Notice.Refused(reason)
                TransferEnd.NO_ANSWER -> Notice.NoAnswer
                TransferEnd.DISCONNECTED -> Notice.Disconnected
                TransferEnd.STORAGE -> Notice.Storage
                TransferEnd.RESUMED -> Notice.Resumed(reason)
                TransferEnd.NOT_STARTED -> Notice.NotStarted(reason)
                TransferEnd.INTERRUPTED -> Notice.Interrupted
                else -> null
            },
        )
        val startsExchange = precedesExchange
        precedesExchange = false
        sync.transferEnded(book, startsExchange)
    }

    /** When this fails, the next connection asks again and gets the same answer. */
    private fun forgetHandedOver() {
        if (player.library.handedOver != null) player.commit { it.copy(handedOver = null) }
    }

    // Receiver

    private fun offered(id: String, theirs: BookState) {
        val current = incoming?.takeIf { it.isActive }
        // Its record says `STARTING` during the start, which would pass for one broken by a restart.
        if (current?.id == id && current.phase != IncomingTransfer.Phase.TAKING) return
        player.library.transfers[id]?.let { return repeatAnswer(id, it) }
        when {
            current?.phase == IncomingTransfer.Phase.TAKING -> if (current.id != id) {
                // The Mac offers what the user has just asked for.
                keep(Status.CANCELLED, current.id)
                incoming = IncomingTransfer.taking(id, clockMs())
            }
            current != null || outgoing != null || claim != null || player.isActive || sync.isBusy ->
                return refuse(id, SyncRefusal.BUSY)
            else -> incoming = IncomingTransfer.offered(id)
        }
        offer = theirs
        sync.remember(theirs)
        feed(In.Offered)
        check(theirs, player.capture()) { refusal ->
            if (incoming?.id == id) feed(In.Checked(refusal, player.needsTap))
            update()
        }
    }

    private fun start(id: String, state: BookState, token: String) {
        val isMine = incoming?.id == id
        if (starting == id || (isMine && incoming?.phase == IncomingTransfer.Phase.STARTING)) return
        player.library.transfers[id]?.let { return repeatAnswer(id, it) }
        if (!isMine || token != grant) return refuse(id, SyncRefusal.GRANT_VOID)
        feed(In.Tick)
        if (incoming?.phase != IncomingTransfer.Phase.READY) return feed(In.Start(null))
        if (!keep(Status.STARTING, id)) return feed(In.Start(SyncRefusal.STORAGE))
        offer = state
        starting = id
        check(state, isSaved = true) { refusal ->
            if (starting == id) {
                starting = null
                feed(In.Start(refusal))
            }
            update()
        }
    }

    private fun cancelled(id: String) {
        if (incoming?.id == id && incoming?.isActive == true) return feed(In.Cancel)
        player.library.transfers[id]?.let { return repeatAnswer(id, it) }
        keep(Status.CANCELLED, id)
        send("CANCELLED", id, LinkBody(state = openState()))
    }

    private fun check(theirs: BookState, isSaved: Boolean, answer: (SyncRefusal?) -> Unit) {
        val refusal = prepareRefusal(
            busy = false, recognizing = player.isRecognizing, copy = player.library.match(theirs),
            isOpen = theirs.book == player.openBook, question = sync.needsQuestion(theirs.book, sync.stateOf(theirs.book), theirs),
            saved = isSaved, device = null,
        )
        if (refusal != null) answer(refusal) else player.checkReadiness(theirs.place, answer)
    }

    private fun feed(event: In) {
        val transfer = incoming ?: return
        val id = transfer.id
        for (effect in transfer.on(event, clockMs())) {
            when (effect) {
                TransferEffect.Do.WAITING -> send("WAITING", id, LinkBody())
                TransferEffect.Do.READY -> {
                    grant = UUID.randomUUID().toString()
                    send("READY", id, LinkBody(grant = grant))
                }
                is TransferEffect.Refuse -> {
                    reason = effect.reason
                    keep(Status.REFUSED, id, effect.reason)
                    refuse(id, effect.reason)
                }
                TransferEffect.Do.BEGIN -> offer?.let {
                    player.begin(it.place, it.ratePercent) {
                        if (incoming?.id == id) feed(In.Grows)
                        update()
                    }
                }
                TransferEffect.Do.KEEP -> feed(if (keepBegun(id)) In.Saved else In.NotSaved)
                TransferEffect.Do.STARTED -> send("STARTED", id, LinkBody(state = openState()))
                TransferEffect.Do.STOP -> player.stopBegun()
                TransferEffect.Do.FAILED -> {
                    keep(Status.FAILED, id)
                    send("FAILED", id, LinkBody(state = openState()))
                }
                TransferEffect.Do.INTERRUPTED -> {
                    keep(Status.INTERRUPTED, id)
                    send("FAILED", id, LinkBody(reason = INTERRUPTED, state = openState()))
                }
                TransferEffect.Do.CANCELLED -> {
                    keep(Status.CANCELLED, id)
                    send("CANCELLED", id, LinkBody(state = openState()))
                }
                TransferEffect.Do.ABANDON -> keep(Status.CANCELLED, id)
                TransferEffect.Do.PLAY_HERE -> playHere()
                TransferEffect.Do.CLAIM -> sendClaim()
                is TransferEffect.End -> receiverEnded(effect.end)
                else -> Unit
            }
        }
    }

    private fun keepBegun(id: String): Boolean {
        val theirs = offer ?: return false
        val book = theirs.book ?: return false
        val now = sync.wallMs()
        expectsStart = true
        return player.keepBegun { library ->
            val moved = library.books.getValue(book).transferred(theirs, library.installation, now, sync.durationsOf(book))
            library.with(book, moved).keeping(TransferRecord(Status.STARTED, now), id)
        }.also { expectsStart = false }
    }

    private fun receiverEnded(end: TransferEnd) {
        val isTaken = incoming?.isTaken == true
        // The last checks can still be running. Without this, `START` would later pass for one broken by a restart.
        if (starting != null) {
            starting = null
            if (end == TransferEnd.EXPIRED || end == TransferEnd.DISCONNECTED) feed(In.Start(null))
        }
        when (end) {
            TransferEnd.STARTED -> notify(Notice.StartedHere)
            TransferEnd.STORAGE -> notify(Notice.Storage)
            TransferEnd.FAILED -> notify(Notice.FailedHere(null))
            TransferEnd.REFUSED -> if (isTaken) notify(Notice.FailedHere(reason))
            TransferEnd.EXPIRED, TransferEnd.DISCONNECTED -> if (isTaken) notify(Notice.FailedHere(null))
            else -> Unit
        }
        sync.transferEnded(offer?.book, startsExchange = false)
    }

    /** The same ID always gets the same answer. */
    private fun repeatAnswer(id: String, record: TransferRecord) {
        when (record.status) {
            Status.STARTED -> send("STARTED", id, LinkBody(state = openState()))
            Status.REFUSED -> refuse(id, record.refusal ?: SyncRefusal.GRANT_VOID)
            Status.CANCELLED -> send("CANCELLED", id, LinkBody(state = openState()))
            Status.FAILED -> send("FAILED", id, LinkBody(state = openState()))
            // The app ended between the start and its result, so there may have been sound.
            Status.STARTING, Status.INTERRUPTED -> {
                keep(Status.INTERRUPTED, id)
                send("FAILED", id, LinkBody(reason = INTERRUPTED, state = openState()))
            }
        }
    }

    // Claim

    /** Another book or another copy plays on the Mac. It only has to pause. */
    private fun sendClaim() {
        val message = LinkMessage("CLAIM")
        claim = Claim(message.id, clockMs() + CLAIM_MS)
        send?.invoke(message)
    }

    private fun released(message: LinkMessage) {
        if (message.type == "RELEASED" || message.body.reason == SyncRefusal.NOT_PLAYING.name) return playHere()
        claim = null
        notify(Notice.NotReleased(SyncRefusal.entries.find { it.name == message.body.reason }))
    }

    private fun claimed(id: String) {
        val refusal = when {
            // When both claim at once, the phone goes first.
            isActive -> SyncRefusal.BUSY
            !player.isActive -> SyncRefusal.NOT_PLAYING
            else -> {
                player.pauseForSync()
                if (player.capture()) null.also { notify(Notice.PausedForMac) } else SyncRefusal.STORAGE.also { playHere() }
            }
        }
        val body = LinkBody(reason = refusal?.name, state = openState())
        send?.invoke(LinkMessage(if (refusal == null) "RELEASED" else "REFUSED", body, id))
    }

    // Helpers

    /** Tells about any sound here, also while the open files are being recognized. */
    private fun openState() = sync.stateOf(player.openBook).copy(playing = player.isActive)

    private fun playHere() {
        claim = null
        expectsStart = true
        player.startListening()
    }

    private fun refuse(id: String, reason: SyncRefusal) = send("REFUSED", id, LinkBody(reason = reason.name, state = openState()))

    private fun keep(status: Status, id: String, refusal: SyncRefusal? = null) =
        player.commit { it.keeping(TransferRecord(status, sync.wallMs(), refusal), id) }

    private fun send(type: String, id: String, body: LinkBody) {
        send?.invoke(LinkMessage(type, body.copy(transfer = id)))
    }

    private fun notify(notice: Notice?) {
        view = view.copy(notice = notice)
    }

    /** Shows the current step and waits for the next deadline. */
    private fun update() {
        val progress = when (outgoing?.phase) {
            OutgoingTransfer.Phase.PREPARING -> Progress.PREPARING
            OutgoingTransfer.Phase.WAITING -> Progress.WAITING_FOR_TAP
            OutgoingTransfer.Phase.HANDED_OVER ->
                if (hasAsked || send == null || source == null) Progress.UNRESOLVED else Progress.STARTING_THERE
            OutgoingTransfer.Phase.OVER, null -> when (incoming?.phase) {
                IncomingTransfer.Phase.TAKING -> Progress.TAKING
                IncomingTransfer.Phase.ASKING -> Progress.ASKING
                IncomingTransfer.Phase.CHECKING, IncomingTransfer.Phase.READY, IncomingTransfer.Phase.STARTING -> Progress.STARTING_HERE
                IncomingTransfer.Phase.EXPIRED, IncomingTransfer.Phase.OVER, null -> Progress.TAKING.takeIf { claim != null }
            }
        }
        view = view.copy(progress = progress)
        val current = ++timer
        val deadline = listOfNotNull(outgoing?.deadlineMs, incoming?.deadlineMs, claim?.deadlineMs).minOrNull() ?: return
        after(maxOf(0, deadline - clockMs())) { if (current == timer) tick() }
    }

    companion object {
        internal val TYPES = setOf(
            "CLAIM", "RELEASED", "TAKE", "PREPARE", "WAITING", "READY", "START", "STARTED", "FAILED", "CANCEL", "CANCELLED",
        )
        private const val INTERRUPTED = "INTERRUPTED"
        private const val CLAIM_MS = 2_000L
    }
}
