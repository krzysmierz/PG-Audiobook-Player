package pg.audiobook.link

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import pg.audiobook.domain.BookState
import pg.audiobook.domain.CopyMatch
import pg.audiobook.domain.GrantCheck
import pg.audiobook.domain.PhoneSettlement
import pg.audiobook.domain.PlayerChange
import pg.audiobook.domain.Revision
import pg.audiobook.domain.Side
import pg.audiobook.domain.SyncChange
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.SyncResult
import pg.audiobook.domain.SyncedBook
import pg.audiobook.domain.SyncedBooks
import pg.audiobook.domain.Verdict
import pg.audiobook.domain.judge
import pg.audiobook.domain.losingTo
import pg.audiobook.domain.settleOnPhone
import pg.audiobook.domain.syncRefusal
import pg.audiobook.domain.toHistory

/**
 * The phone side of synchronization. The Mac decides conflicts, the phone reports its state and takes results. Everything
 * runs on the main thread, one event after another, because saving takes a moment and the next message must see its result.
 */
class PhoneSync(
    private val books: SyncedBooks, private val scope: CoroutineScope,
    /** Counts sleep too. */
    private val clockMs: () -> Long,
    private val wallMs: () -> Long = System::currentTimeMillis,
) {
    data class Question(val id: String, val uid: String, val phone: BookState, val mac: BookState, val isAnswered: Boolean = false)

    /** The last outcome worth telling the user. */
    sealed interface Notice {
        data object SetOnMac : Notice
        data object SetByMac : Notice
        data object NoAnswer : Notice
        data object Storage : Notice
        data class Refused(val reason: SyncRefusal?) : Notice
    }

    data class View(
        val isConnected: Boolean = false,
        /** The catalogue and the places from before the connection are the same on both devices. */
        val isReady: Boolean = false,
        /** The newest state of every book that the Mac reported on this connection. */
        val states: Map<String, BookState> = emptyMap(),
        /** The state of the player on the Mac, also with a book unknown here. */
        val mac: BookState? = null,
        val questions: List<Question> = emptyList(),
        val isSyncing: Boolean = false,
        /** The Mac is playing this book and waits for [confirm] or [cancel]. */
        val needsConfirmation: Boolean = false,
        val notice: Notice? = null,
    )

    private class Command(val id: String, val uid: String, val sent: BookState, val grant: String?, val attempts: Int)

    /** A consent to interrupt listening here. */
    private class Grant(val token: String, val uid: String, val deadlineMs: Long) {
        /** The user has done something since. */
        @Volatile var isVoid = false
    }


    private val views = MutableStateFlow(View())
    val view: StateFlow<View> = views

    private var job: Job? = null
    private var events = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    private var send: ((LinkMessage) -> Unit)? = null
    private var exchange: SharedExchange? = null
    private var command: Command? = null
    private var grant: Grant? = null
    private var timer: Job? = null
    private var sentAtMs: Long? = null

    /** Takes the messages of this connection, as long as no other has replaced it. */
    internal fun connected(partner: Greeting, send: (LinkMessage) -> Unit, close: () -> Unit): (LinkMessage) -> Unit {
        disconnected()
        this.send = send
        views.update { it.copy(isConnected = true, notice = null) }
        val shared = SharedExchange(books, partner, send, ::exchanged, ::sendStates)
        exchange = shared
        val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED).also { events = it }
        job = scope.launch {
            shared.pump()
            for (event in queue) event()
        }
        return { message -> queue.trySend { if (!handle(message)) close() } }
    }

    fun disconnected() {
        job?.cancel()
        job = null
        timer?.cancel()
        send = null
        exchange = null
        grant = null
        sentAtMs = null
        val wasWaiting = command != null
        command = null
        views.update { View(notice = if (wasWaiting) Notice.NoAnswer else it.notice) }
    }

    /** Runs after everything that has come before, on this connection only. */
    private fun enqueue(event: suspend () -> Unit) {
        if (send != null) events.trySend(event)
    }

    /** `false` when the message is damaged, so the connection has to close. */
    private suspend fun handle(message: LinkMessage): Boolean {
        val body = message.body
        val state = body.state
        if (state != null && !state.isValid(null)) return false
        when (message.type) {
            in SharedExchange.TYPES -> return exchange?.handle(message) ?: true
            "STATE" -> received(state ?: return false)
            "STATE_ACK" -> acknowledged(body.uid ?: return false, body.basis ?: return false)
            "STATE_GET" -> scope.launch {
                val isAdvancing = books.isAdvancing()
                enqueue { sendOpenState(message.id, isAdvancing) }
            }
            "CONFLICT" -> ask(body.conflict ?: return false, state ?: return false, body.phoneState ?: return false)
            "RESOLVED" -> resolved(state ?: return false, body.basis ?: return false, body.choice, body.conflict, message.id)
            "SYNC_SET" -> receivedSync(state ?: return false, body.basis ?: return false, body.grant, message.id)
            "SYNC_APPLIED" -> syncApplied(state ?: return false, message.re)
            "REFUSED" -> syncRefused(message)
        }
        return true
    }

    // Changes here

    fun playerChanged(change: PlayerChange) {
        if (change == PlayerChange.PAUSED || change == PlayerChange.MOVED || change == PlayerChange.OPENED) {
            grant?.isVoid = true
            grant = null
        }
        if (change == PlayerChange.STARTED || change == PlayerChange.MOVED || change == PlayerChange.OPENED) views.update { it.copy(notice = null) }
        val sentAt = sentAtMs
        if (change == PlayerChange.PROGRESS && sentAt != null && clockMs() - sentAt < SEND_INTERVAL_MS) return
        val changed = books.openId
        enqueue {
            if (exchange?.isReady != true) return@enqueue
            // The user can have opened another book before this event, and the last place in the previous one must not wait.
            if (changed != null && changed != books.openId) books.uidOf(changed)?.let { sendState(it) }
            sendOpenState()
        }
    }

    /** A book that is not in the player. */
    fun bookChanged(uid: String) = enqueue { if (exchange?.isReady == true) sendState(uid) }

    /** Anything shared apart from the places. */
    fun libraryChanged() = enqueue { exchange?.pump() }

    // State

    private suspend fun exchanged() {
        views.update { it.copy(isReady = true) }
        sendStates(books.touched().map { it.uid })
        sendOpenState()
    }

    private suspend fun sendStates(uids: List<String>) {
        // The last one tells what is in the player.
        val open = books.open()?.uid
        uids.filter { it != open }.forEach { sendState(it) }
        if (open in uids) sendOpenState()
    }

    private suspend fun sendState(uid: String, re: String? = null) {
        val book = books.find(uid) ?: return
        if (book.isOpen) sentAtMs = clockMs()
        send?.invoke(message("STATE", LinkBody(state = book.toState(wallMs()).also(::showOwn)), re))
    }

    private suspend fun sendOpenState(re: String? = null, isPlaying: Boolean = books.isPlaying) {
        sentAtMs = clockMs()
        val state = books.open()?.toState(wallMs())?.also(::showOwn) ?: BookState(open = true)
        send?.invoke(message("STATE", LinkBody(state = state.copy(playing = isPlaying)), re))
    }

    private fun show(state: BookState) = views.update { view ->
        val uid = state.uid
        view.copy(
            states = if (uid == null) view.states else view.states + (uid to state),
            mac = if (state.open) state else view.mac?.takeIf { it.uid != uid },
            questions = view.questions.map { if (it.uid == uid) it.copy(mac = state) else it },
        )
    }

    /** The answer to a question means the current place of the chosen device, so the question has to show it. */
    private fun showOwn(state: BookState) = views.update { view ->
        view.copy(questions = view.questions.map { if (it.uid == state.uid) it.copy(phone = state) else it })
    }

    /** The Mac took the phone's state, so it now stands in the same place. */
    private suspend fun acknowledged(uid: String, revision: Revision) {
        val old = views.value.states[uid] ?: return
        val mine = books.find(uid)?.toState(wallMs()) ?: return
        if (mine.revision.comparedTo(revision) != Revision.Order.EQUAL || old.revision.comparedTo(revision) != Revision.Order.OLDER) return
        show(old.copy(revision = mine.revision, cycle = mine.cycle, place = mine.place, globalMs = mine.globalMs, furthest = mine.furthest, finishedAtMs = mine.finishedAtMs))
    }

    private suspend fun received(theirs: BookState) {
        show(theirs)
        val uid = theirs.uid ?: return
        // Taking the Mac's place now would change what the user asked to send.
        if (command?.uid == uid) return
        var settled: PhoneSettlement? = null
        val isSaved = books.change(uid) { mine ->
            // Places never move between different files (D-03). The screen shows the other one.
            if (!mine.hasFilesOf(theirs)) return@change null
            settleOnPhone(mine, theirs, books.installation, wallMs()).also { settled = it }.change
        }
        if (!isSaved) return notify(Notice.Storage)
        val result = settled ?: return
        if (result.acknowledges) send?.invoke(message("STATE_ACK", LinkBody(basis = theirs.revision, uid = uid)))
        if (result.answers) sendState(uid)
        // Changes that are no longer independent need no answer.
        if (views.value.questions.any { it.uid == uid }) {
            val order = books.find(uid)?.listening?.revision?.comparedTo(theirs.revision)
            if (order != Revision.Order.INDEPENDENT) closeQuestion(uid)
        }
    }

    private fun SyncedBook.hasFilesOf(state: BookState) = copy != null && copy == state.copy && state.isValid(hashes)

    // Conflicts

    private fun ask(id: String, mac: BookState, phone: BookState): Boolean {
        val uid = mac.uid ?: return false
        if (!phone.isValid(null)) return false
        show(mac)
        views.update { it.copy(questions = it.questions.filter { question -> question.uid != uid } + Question(id, uid, phone, mac)) }
        return true
    }

    private fun closeQuestion(uid: String) = views.update { it.copy(questions = it.questions.filter { question -> question.uid != uid }) }

    fun answer(question: String, choice: Side) {
        if (views.value.questions.none { it.id == question && !it.isAnswered }) return
        setAnswered(question, true)
        send?.invoke(message("RESOLVE", LinkBody(conflict = question, choice = choice)))
    }

    private fun setAnswered(question: String?, isAnswered: Boolean) = views.update { view ->
        view.copy(questions = view.questions.map { if (it.id == question) it.copy(isAnswered = isAnswered) else it })
    }

    private suspend fun resolved(result: BookState, basis: Revision, choice: Side?, question: String?, id: String) {
        val uid = result.uid ?: return
        // The last saved revision decides. Saving first would change it on every message while the phone is playing.
        var isCurrent = false
        var mustPause = false
        val isPossible = books.change(uid, asLastSaved = true) { mine ->
            isCurrent = mine.hasFilesOf(result) && mine.listening.revision.comparedTo(basis) == Revision.Order.EQUAL
            mustPause = mine.isPlaying && choice == Side.MAC
            null
        }
        if (!isPossible) {
            setAnswered(question, false)
            notify(Notice.Storage)
        } else if (isCurrent && command?.uid != uid) {
            if (mustPause) books.pause()
            var isTaken = false
            val isSaved = books.change(uid, asLastSaved = !mustPause) { mine ->
                if (!mustPause && mine.listening.revision.comparedTo(basis) != Revision.Order.EQUAL) return@change null
                // An import can have changed the files since the first check.
                if (!mine.hasFilesOf(result)) return@change null
                isTaken = true
                val me = books.installation
                // Only the phone knows that it has not taken the place of the Mac, which then leaves it too.
                if (mine.isPlaying) SyncChange(mine.listening.keepPlace(result, me), listOfNotNull(result.toHistory(wallMs()).takeIf { !mine.listening.isSamePlace(result) }))
                else SyncChange(mine.listening.adopt(result, mine.cycles[result.cycle], me, wallMs()), mine.listening.losingTo(result, wallMs()))
            }
            when {
                isTaken && isSaved -> {
                    closeQuestion(uid)
                    views.update { it.copy(notice = it.notice.takeIf { notice -> notice != Notice.Refused(SyncRefusal.CONFLICT) }) }
                }
                // The Mac repeats an answer by itself only when the phone's state has changed.
                isTaken -> {
                    setAnswered(question, false)
                    notify(Notice.Storage)
                }
            }
        } else if (isCurrent) {
            setAnswered(question, false)
        }
        sendState(uid, id)
    }

    // Synchronizuj, sender

    /** Sets the place of the phone on the Mac. */
    fun sync() = enqueue {
        if (command != null) return@enqueue
        views.update { it.copy(notice = null) }
        val open = books.open()
        if (open == null || open.copy == null) return@enqueue notify(Notice.Refused(SyncRefusal.CHECKING))
        start(open.uid, grant = null, attempts = 1)
    }

    /** The user agreed to interrupt listening on the Mac. */
    fun confirm() = enqueue {
        val old = command
        if (views.value.needsConfirmation && old != null) start(old.uid, old.grant, attempts = 1)
    }

    fun cancel() = enqueue { finishCommand(null) }

    private suspend fun start(uid: String, grant: String?, attempts: Int) {
        // Also saves the current place, which the disk can refuse.
        var sent: BookState? = null
        if (!books.change(uid) { mine -> null.also { sent = mine.toState(wallMs()) } } || sent == null) return finishCommand(Notice.Storage)
        val next = Command(UUID.randomUUID().toString(), uid, sent!!, grant, attempts)
        command = next
        views.update { it.copy(isSyncing = true, needsConfirmation = false) }
        val body = LinkBody(state = next.sent, basis = views.value.states[uid]?.revision ?: Revision(), grant = grant)
        send?.invoke(message("SYNC_SET", body, id = next.id))
        finishAfter(ANSWER_MS, Notice.NoAnswer)
    }

    private fun finishAfter(delayMs: Long, notice: Notice) {
        timer?.cancel()
        val waiting = command
        timer = scope.launch {
            delay(delayMs)
            enqueue { if (command === waiting) finishCommand(notice) }
        }
    }

    private suspend fun finishCommand(notice: Notice?) {
        timer?.cancel()
        val uid = command?.uid
        command = null
        views.update { it.copy(isSyncing = false, needsConfirmation = false, notice = notice ?: it.notice) }
        // The Mac's newer state may have waited here. The answer also restarts a conflict that waited there.
        uid?.let { views.value.states[it] }?.let { received(it) }
    }

    private suspend fun syncApplied(state: BookState, re: String?) {
        val done = command
        if (done == null || done.id != re || done.uid != state.uid) return received(state)
        show(state)
        var isSameCopy = false
        val isSaved = books.change(done.uid) { mine ->
            // An import can have changed the files since the command.
            if (!mine.hasFilesOf(state)) return@change null
            isSameCopy = true
            val me = books.installation
            val isUnchanged = !mine.isPlaying && mine.listening.revision.comparedTo(done.sent.revision) == Revision.Order.EQUAL
            SyncChange(if (isUnchanged) mine.listening.adopt(state, mine.cycles[state.cycle], me, wallMs()) else mine.listening.keepPlace(state, me), conflict = mine.conflict)
        }
        finishCommand(if (!isSaved) Notice.Storage else if (isSameCopy) Notice.SetOnMac else Notice.Refused(SyncRefusal.COPY_DIFFERS))
    }

    private suspend fun syncRefused(message: LinkMessage) {
        val old = command
        if (old == null || old.id != message.re) return
        val reason = message.body.reason?.let { name -> SyncRefusal.entries.find { it.name == name } }
        message.body.state?.let(::show)
        when {
            reason == SyncRefusal.ACTIVE && message.body.grant != null -> {
                command = Command(old.id, old.uid, old.sent, message.body.grant, old.attempts)
                views.update { it.copy(isSyncing = false, needsConfirmation = true) }
                finishAfter(GRANT_MS, Notice.Refused(SyncRefusal.GRANT_EXPIRED))
            }
            reason == SyncRefusal.STALE && old.attempts < 3 -> start(old.uid, null, old.attempts + 1)
            else -> finishCommand(Notice.Refused(reason))
        }
    }

    // Synchronizuj, receiver

    private suspend fun receivedSync(theirs: BookState, basis: Revision, token: String?, id: String) {
        val uid = theirs.uid ?: return
        books.outcome(id)?.let { return reply(it, id) }
        var refusal: SyncRefusal? = SyncRefusal.NO_COPY
        var mine: BookState? = null
        fun decide(book: SyncedBook, grant: GrantCheck, expected: Revision) {
            val state = book.toState(wallMs())
            mine = state
            val match = book.matches(theirs).let { if (it == CopyMatch.SAME && !theirs.isValid(book.hashes)) CopyMatch.COPY_DIFFERS else it }
            refusal = syncRefusal(match, needsQuestion(uid, state, theirs), book.isPlaying, grant, state.revision.comparedTo(expected) == Revision.Order.EQUAL)
        }
        val check = check(token, uid)
        val consent = grant.takeIf { check == GrantCheck.VALID }
        if (!books.change(uid) { null.also { _ -> decide(it, check, basis) } }) return reply(SyncResult(SyncRefusal.STORAGE), id)
        refusal?.let { return refuse(it, mine, uid, id) }
        var expected = basis
        if (consent != null) {
            if (consent.isVoid) return refuse(SyncRefusal.GRANT_VOID, mine, uid, id)
            // Only the user can take the consent back, not this pause.
            grant = null
            books.pause()
            grant = consent
            if (!books.change(uid) { null.also { _ -> expected = it.listening.revision } }) return reply(SyncResult(SyncRefusal.STORAGE), id)
        }
        refusal = SyncRefusal.NO_COPY
        var result: SyncResult? = null
        val isSaved = books.change(uid) { book ->
            // The user can have moved, started or left the book since the decision.
            decide(book, GrantCheck.NONE, expected)
            if (consent != null && (consent.isVoid || refusal == SyncRefusal.ACTIVE || refusal == SyncRefusal.STALE)) refusal = SyncRefusal.GRANT_VOID
            if (refusal != null) return@change null
            val next = book.listening.set(theirs, book.cycles[theirs.cycle], books.installation, wallMs())
            val applied = SyncResult(state = book.copy(listening = next, isPlaying = false).toState(wallMs())).also { result = it }
            SyncChange(next, book.listening.losingTo(theirs, wallMs()), book.conflict, id to applied)
        }
        grant = null
        if (!isSaved) {
            notify(Notice.Storage)
            return reply(SyncResult(SyncRefusal.STORAGE), id)
        }
        refusal?.let { return refuse(it, mine, uid, id) }
        notify(Notice.SetByMac)
        reply(result!!, id)
    }

    /** Saved too, so a repeated command cannot succeed later, for example after the missing files come back. */
    private suspend fun refuse(reason: SyncRefusal, mine: BookState?, uid: String, id: String) {
        val result = SyncResult(reason, mine, if (reason == SyncRefusal.ACTIVE) makeGrant(uid) else null)
        books.keep(id, result)
        reply(result, id)
    }

    /** An open question, or changes that need one. */
    private fun needsQuestion(uid: String, mine: BookState, theirs: BookState) = views.value.questions.any { it.uid == uid } ||
        (mine.revision.comparedTo(theirs.revision) == Revision.Order.INDEPENDENT && judge(theirs, mine) == Verdict.ASK)

    private fun check(token: String?, uid: String): GrantCheck {
        if (token == null) return GrantCheck.NONE
        val given = grant
        if (given == null || given.token != token || given.uid != uid) return GrantCheck.VOID
        return if (clockMs() < given.deadlineMs) GrantCheck.VALID else GrantCheck.EXPIRED
    }

    private fun makeGrant(uid: String) = UUID.randomUUID().toString().also { grant = Grant(it, uid, clockMs() + GRANT_MS) }

    private fun reply(result: SyncResult, id: String) {
        val body = LinkBody(reason = result.refusal?.name, state = result.state, grant = result.grant)
        send?.invoke(message(if (result.refusal == null) "SYNC_APPLIED" else "REFUSED", body, id))
    }

    private fun notify(notice: Notice) = views.update { it.copy(notice = notice) }

    fun dismissNotice() = views.update { it.copy(notice = null) }

    internal companion object {
        val TYPES = setOf("STATE", "STATE_ACK", "STATE_GET", "CONFLICT", "RESOLVED", "SYNC_SET", "SYNC_APPLIED", "REFUSED") + SharedExchange.TYPES
        private const val ANSWER_MS = 10_000L
        private const val GRANT_MS = 60_000L
        private const val SEND_INTERVAL_MS = 15_000L
    }
}
