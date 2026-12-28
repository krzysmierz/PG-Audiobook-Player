package pg.audiobook.link

import pg.audiobook.domain.BookRecord
import pg.audiobook.domain.BookState
import pg.audiobook.domain.CopyMatch
import pg.audiobook.domain.GrantCheck
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.Revision
import pg.audiobook.domain.Side
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.SyncResult
import pg.audiobook.domain.SyncedPlayer
import pg.audiobook.domain.Verdict
import pg.audiobook.domain.globalPosition
import pg.audiobook.domain.judge
import pg.audiobook.domain.match
import pg.audiobook.domain.syncRefusal
import pg.audiobook.domain.toState
import java.util.UUID
import kotlin.math.abs

/** The phone side of POC-04. The Mac decides conflicts, the phone reports its state and takes results. Main thread only. */
class PhoneSync(
    private val player: SyncedPlayer,
    /** Counts sleep too. */
    private val clockMs: () -> Long,
    private val wallMs: () -> Long,
    private val after: (delayMs: Long, action: () -> Unit) -> Unit,
    private val log: (String) -> Unit = {},
    private val onViewChanged: (View) -> Unit,
) {
    data class Question(val id: String, val book: String, val mac: BookState, val isAnswered: Boolean = false)

    /** The last outcome worth telling the user. */
    sealed interface Notice {
        data object SetOnMac : Notice
        data object SetByMac : Notice
        data object NoAnswer : Notice
        data object Storage : Notice
        data class Refused(val reason: SyncRefusal?) : Notice
    }

    data class View(
        val connected: Boolean = false,
        /** The book open on the Mac, as last reported on this connection. */
        val mac: BookState? = null,
        val questions: List<Question> = emptyList(),
        val syncing: Boolean = false,
        /** The Mac is playing this book and waits for [confirm] or [cancel]. */
        val needsConfirmation: Boolean = false,
        val notice: Notice? = null,
    )

    private class Command(val id: String, val book: String, val sent: BookState, val grant: String?, val attempts: Int)

    private class Grant(val token: String, val book: String, val deadlineMs: Long, var isVoid: Boolean = false)

    var view = View()
        private set(value) {
            if (field == value) return
            field = value
            onViewChanged(value)
        }

    private var send: ((LinkMessage) -> Unit)? = null

    /** The newest state of every book the Mac reported on this connection. */
    private val states = mutableMapOf<String, BookState>()
    private var command: Command? = null
    private var grant: Grant? = null
    private var sentAtMs: Long? = null
    private var commandTimer = 0

    init {
        player.onChange = ::playerChanged
    }

    fun connected(connection: LinkConnection) = connected(connection::send)

    internal fun connected(send: (LinkMessage) -> Unit) {
        disconnected()
        this.send = send
        view = view.copy(connected = true, notice = null)
        player.capture()
        player.library.books.keys.filter { it != player.openBook }.forEach { sendState(it) }
        sendOpenState()
    }

    fun disconnected() {
        send = null
        states.clear()
        grant = null
        sentAtMs = null
        if (command != null) finishCommand(Notice.NoAnswer)
        view = view.copy(connected = false, mac = null, questions = emptyList())
    }

    /** `false` when the message is damaged, so the connection has to close. */
    internal fun handle(message: LinkMessage): Boolean {
        if (send == null) return true
        val body = message.body
        val state = body.state
        if (state != null && !state.isValid(state.book?.let { player.library.books[it]?.hashes })) return false
        when (message.type) {
            "STATE" -> received(state ?: return false)
            "STATE_ACK" -> acknowledged(body.book, body.basis)
            "STATE_GET" -> player.checkAdvancing { advancing -> sendOpenState(message.id, advancing) }
            "CONFLICT" -> {
                val question = Question(body.conflict ?: return false, state?.book ?: return false, state)
                view = view.copy(questions = view.questions.filter { it.book != question.book } + question)
            }
            "RESOLVED" -> resolved(state ?: return false, body.basis ?: return false, body.choice, body.conflict, message.id)
            "SYNC_SET" -> receivedSync(state ?: return false, body.basis ?: return false, body.grant, message.id)
            "SYNC_APPLIED" -> syncApplied(state ?: return false, message.re)
            "REFUSED" -> syncRefused(message)
        }
        return true
    }

    // State

    private fun playerChanged(change: PlayerChange) {
        if (change == PlayerChange.PAUSED || change == PlayerChange.MOVED || change == PlayerChange.OPENED) grant?.isVoid = true
        if (change != PlayerChange.PROGRESS && change != PlayerChange.PAUSED) view = view.copy(notice = null)
        if (send == null) return
        val sentAt = sentAtMs
        if (change == PlayerChange.PROGRESS && sentAt != null && clockMs() - sentAt < SEND_INTERVAL_MS) return
        sendOpenState()
    }

    private fun stateOf(book: String?): BookState {
        val open = book == player.openBook
        val record = (if (open) player.openRecord else player.library.books[book]) ?: return BookState()
        return record.toState(book, open, open && player.isActive, wallMs(), if (open) player.durations else emptyList())
    }

    private fun sendState(book: String?, re: String? = null) {
        send?.invoke(LinkMessage("STATE", LinkBody(state = stateOf(book)), re))
    }

    private fun sendOpenState(re: String? = null, playing: Boolean = player.isActive) {
        sentAtMs = clockMs()
        send?.invoke(LinkMessage("STATE", LinkBody(state = stateOf(player.openBook).copy(playing = playing)), re))
    }

    private fun showOnMac(state: BookState) {
        if (state.open) view = view.copy(mac = state)
        else if (state.book != null && view.mac?.book == state.book) view = view.copy(mac = null)
        view = view.copy(questions = view.questions.map { if (it.book == state.book) it.copy(mac = state) else it })
    }

    /** The Mac took the phone's state, so it now stands in the same place. */
    private fun acknowledged(book: String?, revision: Revision?) {
        val old = states[book ?: return] ?: return
        val mine = stateOf(book)
        if (revision == null || mine.revision.comparedTo(revision) != Revision.Order.EQUAL) return
        if (old.revision.comparedTo(revision) != Revision.Order.OLDER) return
        val taken = old.copy(revision = mine.revision, cycle = mine.cycle, place = mine.place, furthest = mine.furthest)
        states[book] = taken
        if (view.mac?.book == book) view = view.copy(mac = taken)
    }

    private fun received(theirs: BookState) {
        showOnMac(theirs)
        val book = theirs.book ?: return
        logTimeDifference(theirs)
        states[book] = theirs
        // Taking the Mac's place now would change what the user asked to send.
        if (command?.book == book) return
        if (book == player.openBook && !player.capture()) return notify(Notice.Storage)
        val me = player.library.installation
        val mine = player.library.books[book]
        if (mine == null) {
            // Kept for the day when the same files are opened here.
            val record = BookRecord(wallMs()).adopt(theirs, me, wallMs(), emptyList()).adoptRate(theirs)
            return acknowledge(theirs, player.commit { it.with(book, record) })
        }
        val withRate = when (mine.rateRevision.comparedTo(theirs.rateRevision)) {
            Revision.Order.OLDER -> mine.adoptRate(theirs)
            else -> mine
        }
        when (mine.revision.comparedTo(theirs.revision)) {
            Revision.Order.EQUAL, Revision.Order.NEWER -> {
                acknowledge(theirs, withRate == mine || change(book) { withRate })
                if (mine.revision.comparedTo(theirs.revision) == Revision.Order.NEWER) sendState(book)
            }
            Revision.Order.OLDER ->
                if (isPlaying(book)) {
                    // Listening here is a change of its own, also before its first periodic save.
                    if (change(book) { withRate.touch(me) }) sendState(book) else notify(Notice.Storage)
                } else {
                    acknowledge(theirs, change(book) { withRate.adopt(theirs, me, wallMs(), durationsOf(book)) })
                }
            Revision.Order.INDEPENDENT -> {
                if (withRate != mine) change(book) { withRate }
                sendState(book)
            }
        }
    }

    /** Sent only when the phone's disk holds everything the Mac reported. */
    private fun acknowledge(theirs: BookState, saved: Boolean) {
        if (saved) send?.invoke(LinkMessage("STATE_ACK", LinkBody(basis = theirs.revision, book = theirs.book))) else notify(Notice.Storage)
    }

    // Conflicts

    fun answer(question: Question, choice: Side) {
        if (view.questions.none { it.id == question.id && !it.isAnswered }) return
        view = view.copy(questions = view.questions.map { if (it.id == question.id) it.copy(isAnswered = true) else it })
        send?.invoke(LinkMessage("RESOLVE", LinkBody(conflict = question.id, choice = choice)))
    }

    private fun resolved(result: BookState, basis: Revision, choice: Side?, question: String?, id: String) {
        val book = result.book ?: return
        val me = player.library.installation
        val mine = player.library.books[book]
        // The saved revision decides. Saving first would change it on every message while the phone is playing.
        if (mine != null && command?.book != book && mine.revision.comparedTo(basis) == Revision.Order.EQUAL) {
            if (isPlaying(book) && choice == Side.MAC) player.pauseForSync()
            val keepsPlace = isPlaying(book)
            val taken = (!keepsPlace || player.capture()) && change(book) {
                if (keepsPlace) it.keepPlace(result, me) else it.adopt(result, me, wallMs(), durationsOf(book), joint = true)
            }
            if (taken) view = view.copy(questions = view.questions.filter { it.id != question && it.book != book })
            else notify(Notice.Storage)
        }
        sendState(book, id)
    }

    // Synchronizuj, sender

    /** Sets the phone's place on the Mac. */
    fun sync() {
        val book = player.openBook ?: return
        if (send == null || command != null) return
        if (!player.capture()) return notify(Notice.Storage)
        view = view.copy(notice = null)
        start(book, grant = null, attempts = 1)
    }

    /** The user agreed to interrupt listening on the Mac. */
    fun confirm() {
        val old = command
        if (!view.needsConfirmation || old == null || !player.capture()) return cancel()
        start(old.book, old.grant, attempts = 1)
    }

    fun cancel() = finishCommand(null)

    private fun start(book: String, grant: String?, attempts: Int) {
        val next = Command(UUID.randomUUID().toString(), book, stateOf(book), grant, attempts)
        command = next
        view = view.copy(syncing = true, needsConfirmation = false)
        val body = LinkBody(state = next.sent, basis = states[book]?.revision ?: Revision(), grant = grant)
        send?.invoke(LinkMessage("SYNC_SET", body, id = next.id))
        wait(ANSWER_MS, Notice.NoAnswer)
    }

    private fun wait(delayMs: Long, notice: Notice) {
        val timer = ++commandTimer
        after(delayMs) { if (timer == commandTimer && command != null) finishCommand(notice) }
    }

    private fun finishCommand(notice: Notice?) {
        commandTimer++
        val book = command?.book
        command = null
        view = view.copy(syncing = false, needsConfirmation = false, notice = notice ?: view.notice)
        if (book == null || send == null) return
        // The Mac's newer state may have waited here. The answer also restarts a conflict that waited there.
        states[book]?.let(::received)
    }

    private fun syncApplied(state: BookState, re: String?) {
        val done = command
        if (done == null || done.id != re || done.book != state.book) return received(state)
        val book = done.book
        val me = player.library.installation
        if (book == player.openBook && !player.capture()) return finishCommand(Notice.Storage)
        val unchanged = !isPlaying(book) &&
            player.library.books[book]?.revision?.comparedTo(done.sent.revision) == Revision.Order.EQUAL
        val saved = change(book) {
            if (unchanged) it.adopt(state, me, wallMs(), durationsOf(book)) else it.keepPlace(state, me)
        }
        showOnMac(state)
        states[book] = state
        finishCommand(if (saved) Notice.SetOnMac else Notice.Storage)
    }

    private fun syncRefused(message: LinkMessage) {
        val old = command
        if (old == null || old.id != message.re) return
        val reason = message.body.reason?.let { name -> SyncRefusal.entries.find { it.name == name } }
        message.body.state?.let {
            showOnMac(it)
            if (it.book == old.book) states[old.book] = it
        }
        when {
            reason == SyncRefusal.ACTIVE && message.body.grant != null -> {
                command = Command(old.id, old.book, old.sent, message.body.grant, old.attempts)
                view = view.copy(syncing = false, needsConfirmation = true)
                wait(GRANT_MS, Notice.Refused(SyncRefusal.GRANT_EXPIRED))
            }
            reason == SyncRefusal.STALE && old.attempts < 3 ->
                if (player.capture()) start(old.book, null, old.attempts + 1) else finishCommand(Notice.Storage)
            else -> finishCommand(Notice.Refused(reason))
        }
    }

    // Synchronizuj, receiver

    private fun receivedSync(theirs: BookState, basis: Revision, token: String?, id: String) {
        player.library.results[id]?.let { return reply(it, id) }
        if (!player.capture()) return reply(SyncResult(wallMs(), SyncRefusal.STORAGE), id)
        val copy = player.library.match(theirs)
        val book = theirs.book
        val record = player.library.books[book]
        if (copy != CopyMatch.SAME || book == null || record == null) {
            val reason = if (copy == CopyMatch.NO_COPY) SyncRefusal.NO_COPY else SyncRefusal.COPY_DIFFERS
            return refuse(reason, stateOf(player.openBook), id)
        }
        val mine = stateOf(book)
        val question = view.questions.any { it.book == book } ||
            (mine.revision.comparedTo(theirs.revision) == Revision.Order.INDEPENDENT && judge(theirs, mine) == Verdict.ASK)
        val refusal = syncRefusal(
            copy, question, mine.playing, check(token, book), mine.revision.comparedTo(basis) == Revision.Order.EQUAL,
        )
        if (refusal != null) return refuse(refusal, mine, id, if (refusal == SyncRefusal.ACTIVE) makeGrant(book) else null)
        grant = null
        if (mine.playing) player.pauseForSync()
        val me = player.library.installation
        val saved = player.commit { library ->
            val set = library.books.getValue(book).set(theirs, me, wallMs())
            val state = set.toState(book, mine.open, false, wallMs(), durationsOf(book))
            library.with(book, set).keeping(SyncResult(wallMs(), state = state), id)
        }
        if (!saved) {
            notify(Notice.Storage)
            return reply(SyncResult(wallMs(), SyncRefusal.STORAGE), id)
        }
        notify(Notice.SetByMac)
        reply(player.library.results.getValue(id), id)
    }

    private fun check(token: String?, book: String): GrantCheck {
        if (token == null) return GrantCheck.NONE
        val given = grant
        if (given == null || given.token != token || given.book != book || given.isVoid) return GrantCheck.VOID
        return if (clockMs() < given.deadlineMs) GrantCheck.VALID else GrantCheck.EXPIRED
    }

    private fun makeGrant(book: String): String {
        val token = UUID.randomUUID().toString()
        grant = Grant(token, book, clockMs() + GRANT_MS)
        return token
    }

    /** Saved too, so a repeated command cannot succeed later, for example after the missing book is opened. */
    private fun refuse(reason: SyncRefusal, mine: BookState, id: String, grant: String? = null) {
        val result = SyncResult(wallMs(), reason, mine, grant)
        player.commit { it.keeping(result, id) }
        reply(result, id)
    }

    private fun reply(result: SyncResult, id: String) {
        val body = LinkBody(reason = result.refusal?.name, state = result.state, grant = result.grant)
        send?.invoke(LinkMessage(if (result.refusal == null) "SYNC_APPLIED" else "REFUSED", body, id))
    }

    // Helpers

    private fun isPlaying(book: String) = player.isActive && player.openBook == book

    private fun durationsOf(book: String) = if (book == player.openBook) player.durations else emptyList()

    private fun change(book: String, edit: (BookRecord) -> BookRecord) =
        player.commit { library -> library.books[book]?.let { library.with(book, edit(it)) } ?: library }

    private fun notify(notice: Notice) {
        view = view.copy(notice = notice)
    }

    private fun logTimeDifference(state: BookState) {
        if (!state.open || state.book != player.openBook) return
        val difference = (globalPosition(player.durations, state.place) ?: return) - (state.globalMs ?: return)
        if (abs(difference) > 100) log("Global time differs by $difference ms in track ${state.place.track}")
    }

    companion object {
        internal val TYPES = setOf("STATE", "STATE_ACK", "STATE_GET", "CONFLICT", "RESOLVED", "SYNC_SET", "SYNC_APPLIED", "REFUSED")
        private const val ANSWER_MS = 10_000L
        private const val GRANT_MS = 60_000L
        private const val SEND_INTERVAL_MS = 15_000L
    }
}
