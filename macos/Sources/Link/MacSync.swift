import Domain
import Foundation
import Observation
import os

/// The Mac side of synchronization. This class alone decides conflicts, so both devices never count different results.
/// Events run one after another, because saving takes a moment and the next message must see its result.
@MainActor @Observable public final class MacSync {
    public struct Question: Equatable, Identifiable, Sendable {
        public let id, uid: String
        public internal(set) var mac, phone: BookState
        /// An answer waits for the phone to take the result.
        public internal(set) var isAnswered = false
    }

    /// The last outcome worth telling the user.
    public enum Notice: Equatable, Sendable {
        case setOnPhone, setByPhone, pausedForPhone, noAnswer
        /// The phone has not answered the previous result yet.
        case busy
        case refused(SyncRefusal?)
        case storage
    }

    public private(set) var isConnected = false
    /// The catalogue and the places from before the connection are the same on both devices.
    public private(set) var isReady = false
    /// The newest state of every book that the phone reported on this connection.
    public private(set) var states: [String: BookState] = [:]
    /// The state of the player on the phone, also with a book unknown here.
    public private(set) var phone: BookState?
    public private(set) var questions: [Question] = []
    public private(set) var notice: Notice?
    public private(set) var isSyncing = false
    /// The phone is listening to this book and waits for `confirm` or `cancel`.
    public private(set) var needsConfirmation = false

    private typealias Event = @MainActor () async -> Void

    private struct Command {
        let id, uid: String
        let sent: BookState
        var grant: String?
        var attempts = 1
    }

    /// A consent to interrupt listening here.
    private final class Grant: Sendable {
        let token, uid: String
        let deadline: ContinuousClock.Instant
        private let voided = OSAllocatedUnfairLock(initialState: false)

        init(token: String, uid: String, deadline: ContinuousClock.Instant) { (self.token, self.uid, self.deadline) = (token, uid, deadline) }

        /// The user has done something since.
        var isVoid: Bool { voided.withLock { $0 } }
        func void() { voided.withLock { $0 = true } }
    }

    @ObservationIgnored private let books: any SyncedBooks
    @ObservationIgnored private let now: () -> ContinuousClock.Instant
    @ObservationIgnored private var send: ((LinkMessage) -> Void)?
    @ObservationIgnored private var close: () -> Void = {}
    @ObservationIgnored private var exchange: SharedExchange?
    @ObservationIgnored private var events: AsyncStream<Event>.Continuation?
    @ObservationIgnored private var job: Task<Void, Never>?
    /// Books with an unanswered `RESOLVED` and its message ID.
    @ObservationIgnored private var awaiting: [String: String] = [:]
    /// Questions already sent on this connection.
    @ObservationIgnored private var asked: Set<String> = []
    @ObservationIgnored private var choices: [String: Side] = [:]
    @ObservationIgnored private var liveCheck: String?
    @ObservationIgnored private var command: Command?
    @ObservationIgnored private var grant: Grant?
    @ObservationIgnored private var lastSent: ContinuousClock.Instant?
    @ObservationIgnored private var timeout: Task<Void, Never>?

    private static let answerTime = Duration.seconds(10)
    private static let grantTime = Duration.seconds(60)
    private static let sendInterval = Duration.seconds(15)

    public init(books: any SyncedBooks, now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.books = books
        self.now = now
    }

    // MARK: Connection

    func greeting() async -> Greeting { Greeting(installation: books.installation, received: await books.received()) }

    func connected(_ partner: Greeting, send: @escaping (LinkMessage) -> Void, close: @escaping () -> Void) {
        disconnected()
        self.send = send
        self.close = close
        isConnected = true
        notice = nil
        let shared = SharedExchange(
            books: books, partner: partner, send: send, onReady: { [weak self] in await self?.exchanged() },
            onAnnounced: { [weak self] in await self?.sendStates(of: $0) })
        exchange = shared
        let (queue, continuation) = AsyncStream<Event>.makeStream()
        events = continuation
        job = Task {
            await shared.pump()
            for await event in queue {
                if Task.isCancelled { return }
                await event()
            }
        }
    }

    func disconnected() {
        job?.cancel()
        events?.finish()
        timeout?.cancel()
        (job, events, send, exchange) = (nil, nil, nil, nil)
        (isConnected, isReady, phone, states, questions) = (false, false, nil, [:], [])
        (awaiting, asked, choices) = ([:], [], [:])
        (liveCheck, grant, lastSent) = (nil, nil, nil)
        if command != nil { notice = .noAnswer }
        command = nil
        isSyncing = false
        needsConfirmation = false
    }

    /// Open questions belong to the pair. The places stay as they are.
    func unpaired() {
        disconnected()
        notice = nil
        Task { await books.forgetPartner() }
    }

    /// Runs after everything that has come before, on this connection only.
    private func enqueue(_ event: @escaping Event) { events?.yield(event) }

    static let kinds = SharedExchange.kinds.union([
        LinkMessage.Kind.state, LinkMessage.Kind.stateAck, LinkMessage.Kind.stateGet, LinkMessage.Kind.resolve,
        LinkMessage.Kind.syncSet, LinkMessage.Kind.syncApplied, LinkMessage.Kind.refused,
    ])

    func receive(_ message: LinkMessage) {
        enqueue { [weak self] in
            guard let self else { return }
            if !(await handle(message)) { close() }
        }
    }

    /// `false` when the message is damaged, so the connection has to close.
    private func handle(_ message: LinkMessage) async -> Bool {
        typealias Kind = LinkMessage.Kind
        let body = message.body
        if let state = body.state, !state.isValid(hashes: nil) { return false }
        switch message.type {
        case _ where SharedExchange.kinds.contains(message.type): return await exchange?.handle(message) ?? true
        case Kind.state:
            guard let state = body.state else { return false }
            await received(state, re: message.re)
        case Kind.stateAck:
            guard let uid = body.uid, let basis = body.basis else { return false }
            await acknowledged(uid, basis)
        case Kind.stateGet: await sendOpenState(re: message.id)
        case Kind.resolve:
            guard let id = body.conflict, let choice = body.choice else { return false }
            await answered(id, choice)
        case Kind.syncSet:
            guard let state = body.state, let basis = body.basis else { return false }
            await receivedSync(state, basis: basis, token: body.grant, id: message.id)
        case Kind.syncApplied:
            guard let state = body.state else { return false }
            await syncApplied(state, re: message.re)
        case Kind.refused: await syncRefused(message)
        default: break
        }
        return true
    }

    // MARK: Changes here

    public func playerChanged(_ change: PlayerChange) {
        if [.paused, .moved, .opened].contains(change) {
            grant?.void()
            grant = nil
        }
        if [.started, .moved, .opened].contains(change), notice != nil { notice = nil }
        if change == .progress, let lastSent, now() - lastSent < Self.sendInterval { return }
        let changed = books.openId
        enqueue { [weak self] in
            guard let self, exchange?.isReady == true else { return }
            // The user can have opened another book before this event, and the last place in the previous one must not wait.
            if let changed, changed != books.openId, let uid = await books.uid(of: changed) { await sendState(of: uid) }
            await sendOpenState()
            if change == .started, phone?.playing == true { checkPhone() }
            // The phone has closed these questions, and only the save on this Mac failed.
            for (uid, theirs) in states where questions.contains(where: { $0.uid == uid }) {
                if await hasTakenProposal(theirs) { await settle(uid) }
            }
        }
    }

    /// A book that is not in the player.
    public func bookChanged(_ uid: String) {
        enqueue { [weak self] in
            guard let self, exchange?.isReady == true else { return }
            await sendState(of: uid)
            await settle(uid)
        }
    }

    /// Anything shared apart from the places.
    public func libraryChanged() { enqueue { [weak self] in await self?.exchange?.pump() } }

    // MARK: State

    private func exchanged() async {
        isReady = true
        await sendStates(of: books.touched().map(\.uid))
        await sendOpenState()
    }

    private func sendStates(of uids: [String]) async {
        // The last one tells what is in the player.
        let open = await books.open()?.uid
        for uid in uids where uid != open { await sendState(of: uid) }
        if let open, uids.contains(open) { await sendOpenState() }
    }

    private func sendState(of uid: String, re: String? = nil) async {
        guard let book = await books.find(uid) else { return }
        if book.isOpen { lastSent = now() }
        let state = book.state(nowMs: wallMs)
        showOwn(state)
        send?(LinkMessage(type: LinkMessage.Kind.state, re: re, body: .init(state: state)))
    }

    private func sendOpenState(re: String? = nil) async {
        lastSent = now()
        var state = await books.open()?.state(nowMs: wallMs) ?? BookState()
        state.open = true
        state.playing = books.isPlaying
        showOwn(state)
        send?(LinkMessage(type: LinkMessage.Kind.state, re: re, body: .init(state: state)))
    }

    private func show(_ state: BookState) {
        if state.open { phone = state } else if phone?.uid == state.uid { phone = nil }
        guard let uid = state.uid else { return }
        states[uid] = state
        if let index = questions.firstIndex(where: { $0.uid == uid }) { questions[index].phone = state }
    }

    /// The answer to a question means the current place of the chosen device, so the question has to show it.
    private func showOwn(_ state: BookState) {
        if let index = questions.firstIndex(where: { $0.uid == state.uid }) { questions[index].mac = state }
    }

    /// The phone took this Mac's state, so it now stands in the same place.
    private func acknowledged(_ uid: String, _ revision: Revision) async {
        guard var taken = states[uid], taken.revision.compared(to: revision) == .older, let book = await books.find(uid),
              book.listening.revision == revision else { return }
        let mine = book.state(nowMs: wallMs)
        (taken.revision, taken.cycle, taken.place, taken.globalMs) = (mine.revision, mine.cycle, mine.place, mine.globalMs)
        (taken.furthest, taken.finishedAtMs) = (mine.furthest, mine.finishedAtMs)
        show(taken)
    }

    private func received(_ state: BookState, re: String?) async {
        if notice == .pausedForPhone, !state.playing { notice = nil }
        let uid = state.uid
        let isReply = uid.map { awaiting[$0] != nil && awaiting[$0] == re } ?? false
        // The phone answers `RESOLVED` with a state, and an earlier one may still be on its way.
        let isEarlier = !isReply && uid.map { awaiting[$0] != nil } == true
        if let uid, isReply {
            awaiting[uid] = nil
            // The Mac repeats an answer by itself only when the phone's state has changed.
            let proposal = await books.find(uid)?.conflict.proposal
            let hasTaken = await hasTakenProposal(state)
            if state.revision == proposal?.basis || hasTaken { setChoice(uid, nil) }
        }
        if re != nil, re == liveCheck {
            liveCheck = nil
            if state.playing, books.isPlaying {
                books.pause()
                show(state)
                notice = .pausedForPhone
            }
        } else if state.playing, books.isPlaying {
            // Only the answer about growing time proves that pausing here leaves sound on the phone.
            show(state)
            return checkPhone()
        }
        if isEarlier { return }
        show(state)
        if let uid { await settle(uid, isReply: isReply) }
    }

    private func checkPhone() {
        guard liveCheck == nil, send != nil else { return }
        let message = LinkMessage(type: LinkMessage.Kind.stateGet)
        liveCheck = message.id
        send?(message)
    }

    /// Compares the saved state with the phone's and applies the rules of the contract.
    private func settle(_ uid: String, isReply: Bool = false) async {
        guard let theirs = states[uid], command?.uid != uid, awaiting[uid] == nil else { return }
        let choice = choices[uid]
        if choice == .phone, await books.open()?.uid == uid, books.isPlaying { books.pause() }
        let (me, nowMs, question) = (books.installation, wallMs, UUID().uuidString)
        let saving = await books.change(uid) { mine -> (SyncChange?, MacSettlement?) in
            // Places never move between different files (D-03). The window shows the other one.
            guard mine.matchesFiles(of: theirs) else { return (nil, nil) }
            let settled = settleOnMac(
                mine, theirs, choice: choice, isReply: isReply, newQuestion: question, me: me, nowMs: nowMs)
            return (settled.change, settled)
        }
        if saving.isRefused { return notSaved(uid) }
        guard case .saved(let found) = saving, let settled = found else { return }
        if settled.isResolved {
            setChoice(uid, nil)
            if notice == .refused(.conflict) { notice = nil }
        }
        let mine = await books.find(uid)
        updateQuestion(uid, settled.change.conflict.question, mine: mine, theirs: theirs)
        if settled.acknowledges {
            send?(LinkMessage(type: LinkMessage.Kind.stateAck, body: .init(basis: theirs.revision, uid: uid)))
        }
        if settled.answers { await sendState(of: uid) }
        switch settled.step {
        case .none: break
        case .ask: ask(uid)
        case .propose:
            guard let proposal = settled.change.conflict.proposal else { break }
            let message = LinkMessage(
                type: LinkMessage.Kind.resolved,
                body: .init(state: proposal.state, basis: proposal.basis, conflict: settled.change.conflict.question, choice: choice))
            awaiting[uid] = message.id
            send?(message)
        }
    }

    // MARK: Conflicts

    private func hasTakenProposal(_ theirs: BookState) async -> Bool {
        guard let uid = theirs.uid, let proposal = await books.find(uid)?.conflict.proposal else { return false }
        return theirs.revision[books.installation] == proposal.state.revision[books.installation]
    }

    private func updateQuestion(_ uid: String, _ id: String?, mine: SyncedBook?, theirs: BookState) {
        guard let id, let mine else { return questions.removeAll { $0.uid == uid } }
        let next = Question(id: id, uid: uid, mac: mine.state(nowMs: wallMs), phone: theirs, isAnswered: choices[uid] != nil)
        if let index = questions.firstIndex(where: { $0.uid == uid }) { questions[index] = next } else { questions.append(next) }
    }

    private func ask(_ uid: String) {
        guard let question = questions.first(where: { $0.uid == uid }), asked.insert(question.id).inserted else { return }
        send?(LinkMessage(
            type: LinkMessage.Kind.conflict, body: .init(state: question.mac, phoneState: question.phone, conflict: question.id)))
    }

    private func setChoice(_ uid: String, _ choice: Side?) {
        choices[uid] = choice
        if let index = questions.firstIndex(where: { $0.uid == uid }) { questions[index].isAnswered = choice != nil }
    }

    public func answer(_ id: String, with choice: Side) { enqueue { [weak self] in await self?.answered(id, choice) } }

    /// The first answer counts, from either device.
    private func answered(_ id: String, _ choice: Side) async {
        guard let question = questions.first(where: { $0.id == id }), !question.isAnswered else { return }
        setChoice(question.uid, choice)
        await settle(question.uid)
    }

    /// An answer that was not saved has to be given again, so the phone gets the question once more too.
    private func notSaved(_ uid: String) {
        notice = .storage
        guard choices[uid] != nil, let question = questions.first(where: { $0.uid == uid }) else { return }
        setChoice(uid, nil)
        asked.remove(question.id)
        ask(uid)
    }

    // MARK: Synchronizuj, sender

    /// Sets this Mac's place on the phone.
    public func sync() {
        enqueue { [weak self] in
            guard let self, command == nil else { return }
            notice = nil
            guard let open = await books.open(), open.copy != nil else { return notice = .refused(.checking) }
            guard awaiting[open.uid] == nil else { return notice = .busy }
            await start(open.uid)
        }
    }

    /// The user agreed to interrupt listening on the phone.
    public func confirm() {
        enqueue { [weak self] in
            guard let self, needsConfirmation, let old = command else { return }
            await start(old.uid, grant: old.grant)
        }
    }

    public func cancel() { enqueue { [weak self] in await self?.finishCommand(nil) } }
    public func dismissNotice() { notice = nil }

    private func start(_ uid: String, grant: String? = nil, attempts: Int = 1) async {
        let nowMs = wallMs
        // Also saves the current place, which the disk can refuse.
        guard case .saved(let sent) = await books.change(uid, { (nil, $0.state(nowMs: nowMs)) }) else { return await finishCommand(.storage) }
        let next = Command(id: UUID().uuidString, uid: uid, sent: sent, grant: grant, attempts: attempts)
        command = next
        isSyncing = true
        needsConfirmation = false
        send?(LinkMessage(
            type: LinkMessage.Kind.syncSet, id: next.id,
            body: .init(state: sent, basis: states[uid]?.revision ?? Revision(), grant: grant)))
        finish(after: Self.answerTime, .noAnswer)
    }

    private func finish(after time: Duration, _ notice: Notice) {
        timeout?.cancel()
        let id = command?.id
        timeout = Task { [weak self] in
            try? await Task.sleep(for: time, clock: .continuous)
            guard !Task.isCancelled else { return }
            self?.enqueue { [weak self] in if self?.command?.id == id { await self?.finishCommand(notice) } }
        }
    }

    private func finishCommand(_ notice: Notice?) async {
        timeout?.cancel()
        let uid = command?.uid
        command = nil
        isSyncing = false
        needsConfirmation = false
        if let notice { self.notice = notice }
        if let uid { await settle(uid) }
    }

    private func syncApplied(_ state: BookState, re: String?) async {
        guard let done = command, done.id == re, done.uid == state.uid else { return await received(state, re: nil) }
        show(state)
        let (me, nowMs) = (books.installation, wallMs)
        let saving = await books.change(done.uid) { mine -> (SyncChange?, Bool?) in
            // An import can have changed the files since the command.
            guard mine.matchesFiles(of: state) else { return (nil, nil) }
            let isUnchanged = !mine.isPlaying && mine.listening.revision == done.sent.revision
            var next = mine.listening
            if isUnchanged { next.adopt(state, past: mine.cycles[state.cycle], by: me, nowMs: nowMs) } else { next.keepPlace(after: state, by: me) }
            return (SyncChange(next, conflict: mine.conflict), isUnchanged)
        }
        if case .saved(false) = saving { await sendState(of: done.uid) }
        await finishCommand(saving.isRefused ? .storage : saving.result.flatMap { $0 } == nil ? .refused(.copyDiffers) : .setOnPhone)
    }

    private func syncRefused(_ message: LinkMessage) async {
        guard var old = command, old.id == message.re else { return }
        let reason = message.body.reason.flatMap(SyncRefusal.init)
        if let state = message.body.state { show(state) }
        switch reason {
        case .active where message.body.grant != nil:
            old.grant = message.body.grant
            command = old
            isSyncing = false
            needsConfirmation = true
            finish(after: Self.grantTime, .refused(.grantExpired))
        case .stale where old.attempts < 3: await start(old.uid, attempts: old.attempts + 1)
        default: await finishCommand(.refused(reason))
        }
    }

    // MARK: Synchronizuj, receiver

    private func receivedSync(_ theirs: BookState, basis: Revision, token: String?, id: String) async {
        guard let uid = theirs.uid else { return }
        if let result = await books.outcome(id) { return reply(result, to: id) }
        let (me, nowMs, check) = (books.installation, wallMs, check(token, uid))
        let hasQuestion = questions.contains { $0.uid == uid }
        struct Decision: Sendable {
            var refusal: SyncRefusal? = .noCopy
            var mine: BookState?
            var applied: SyncResult?
        }
        @Sendable func decide(_ book: SyncedBook, _ grant: GrantCheck, _ expected: Revision) -> Decision {
            let mine = book.state(nowMs: nowMs)
            let match = book.matches(theirs)
            let needsAnswer = hasQuestion || book.conflict.question != nil
                || (mine.revision.compared(to: theirs.revision) == .independent && judge(mac: mine, phone: theirs) == .ask)
            let refusal = syncRefusal(
                copy: match == .same && !theirs.isValid(hashes: book.hashes) ? .copyDiffers : match, question: needsAnswer, playing: book.isPlaying,
                grant: grant, basisIsCurrent: expected == mine.revision)
            return Decision(refusal: refusal, mine: mine)
        }
        let consent = check == .valid ? grant : nil
        let first = await books.change(uid) { (nil, decide($0, check, basis)) }
        if first.isRefused { return reply(SyncResult(refusal: .storage), to: id) }
        let decision = first.result ?? Decision()
        if let reason = decision.refusal { return await refuse(reason, theirs, decision.mine, to: id) }
        var expected = basis
        if let consent {
            if consent.isVoid { return await refuse(.grantVoid, theirs, decision.mine, to: id) }
            // Only the user can take the consent back, not this pause.
            grant = nil
            books.pause()
            grant = consent
            guard case .saved(let paused) = await books.change(uid, { (nil, $0.listening.revision) }) else {
                return reply(SyncResult(refusal: .storage), to: id)
            }
            expected = paused
        }
        let last = await books.change(uid) { [expected] book -> (SyncChange?, Decision) in
            // The user can have moved, started or left the book since the decision.
            var decision = decide(book, .none, expected)
            if let consent, consent.isVoid || decision.refusal == .active || decision.refusal == .stale { decision.refusal = .grantVoid }
            if decision.refusal != nil { return (nil, decision) }
            var next = book
            next.isPlaying = false
            next.listening.set(theirs, past: book.cycles[theirs.cycle], by: me, nowMs: nowMs)
            let result = SyncResult(state: next.state(nowMs: nowMs))
            decision.applied = result
            let history = book.listening.losing(to: theirs, nowMs: nowMs)
            return (SyncChange(next.listening, history: history, conflict: book.conflict, command: id, outcome: result), decision)
        }
        grant = nil
        if last.isRefused {
            notice = .storage
            return reply(SyncResult(refusal: .storage), to: id)
        }
        guard let applied = last.result?.applied else { return await refuse(last.result?.refusal ?? .noCopy, theirs, last.result?.mine, to: id) }
        notice = .setByPhone
        reply(applied, to: id)
    }

    /// Saved too, so a repeated command cannot succeed later, for example after the missing files come back.
    private func refuse(_ reason: SyncRefusal, _ theirs: BookState, _ mine: BookState?, to id: String) async {
        guard let uid = theirs.uid else { return }
        let result = SyncResult(refusal: reason, state: mine, grant: reason == .active ? makeGrant(uid) : nil)
        await books.keep(id, result)
        reply(result, to: id)
        if reason == .conflict, awaiting[uid] == nil {
            show(theirs)
            await settle(uid)
        }
    }

    private func check(_ token: String?, _ uid: String) -> GrantCheck {
        guard let token else { return .none }
        guard let grant, grant.token == token, grant.uid == uid else { return .void }
        return now() < grant.deadline ? .valid : .expired
    }

    private func makeGrant(_ uid: String) -> String {
        let token = UUID().uuidString
        grant = Grant(token: token, uid: uid, deadline: now() + Self.grantTime)
        return token
    }

    private func reply(_ result: SyncResult, to id: String) {
        send?(LinkMessage(
            type: result.refusal == nil ? LinkMessage.Kind.syncApplied : LinkMessage.Kind.refused, re: id,
            body: .init(reason: result.refusal?.rawValue, state: result.state, grant: result.grant)))
    }

    private var wallMs: Int64 { Date.now.ms }
}

extension SyncedBook {
    func matchesFiles(of state: BookState) -> Bool { copy != nil && copy == state.copy && state.isValid(hashes: hashes) }
}
