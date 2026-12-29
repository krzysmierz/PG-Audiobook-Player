import Domain
import Foundation
import Observation
import OSLog

/// The Mac side of POC-04. Transfers of POC-05 live in `transfer`. This class alone decides conflicts, so both devices never count different results.
@MainActor @Observable public final class MacSync {
    public struct Question: Equatable, Sendable {
        public let id, book: String
        public let mac, phone: BookState
        /// An answer waits for the phone to take the result.
        public let isAnswered: Bool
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
    /// The book open on the phone, as last reported on this connection.
    public private(set) var phone: BookState?
    public private(set) var questions: [Question] = []
    public private(set) var notice: Notice?
    public private(set) var isSyncing = false
    /// The phone is listening to this book and waits for `confirm` or `cancel`.
    public private(set) var needsConfirmation = false

    public let transfer: MacTransfer

    @ObservationIgnored let player: any SyncedPlayer
    @ObservationIgnored private let now: () -> ContinuousClock.Instant
    @ObservationIgnored private var send: ((LinkMessage) -> Void)?
    /// The newest state of every book the phone reported on this connection.
    @ObservationIgnored private var states: [String: BookState] = [:]
    /// Books with an unanswered `RESOLVED` and its message ID.
    @ObservationIgnored private var awaiting: [String: String] = [:]
    /// Questions already sent on this connection.
    @ObservationIgnored private var asked: Set<String> = []
    @ObservationIgnored private var choices: [String: Side] = [:]
    /// Books to settle once the player recognizes its open files. Until then any of them may be the one playing.
    @ObservationIgnored private var deferred: Set<String> = []
    @ObservationIgnored private var liveCheck: String?
    @ObservationIgnored private var command: Command?
    @ObservationIgnored private var grant: Grant?
    @ObservationIgnored private var lastSent: ContinuousClock.Instant?
    @ObservationIgnored private var timeout: Task<Void, Never>?

    private struct Command {
        let id, book: String
        let sent: BookState
        var grant: String?
        var attempts = 1
    }

    private struct Grant {
        let token, book: String
        let deadline: ContinuousClock.Instant
        var isVoid = false
    }

    private static let answerTime = Duration.seconds(10)
    private static let grantTime = Duration.seconds(60)
    private static let sendInterval = Duration.seconds(15)
    private static let log = Logger(subsystem: "pg.audiobook.poc", category: "sync")

    public init(player: any SyncedPlayer, now: @escaping () -> ContinuousClock.Instant = { .now }) {
        self.player = player
        self.now = now
        transfer = MacTransfer(player: player, now: now)
        transfer.sync = self
        player.onChange = { [weak self] in self?.playerChanged($0) }
        player.onPlayRequest = { [weak self] in self?.transfer.playRequested() ?? false }
    }

    // MARK: Connection

    func connected(send: @escaping (LinkMessage) -> Void) {
        if isConnected { disconnected() }
        self.send = send
        isConnected = true
        notice = nil
        _ = player.capture()
        // An unresolved transfer comes first. Its end starts the exchange.
        if !transfer.connected(send: send) { sendAllStates() }
        updateQuestions()
    }

    func disconnected() {
        send = nil
        isConnected = false
        phone = nil
        (states, awaiting, asked, choices, deferred) = ([:], [:], [], [:], [])
        (liveCheck, grant, lastSent) = (nil, nil, nil)
        if command != nil { finishCommand(.noAnswer) }
        transfer.disconnected()
        updateQuestions()
    }

    /// Open questions and transfers belong to the pair. The places stay as they are.
    func unpaired() {
        send = nil
        isConnected = false
        transfer.unpaired()
        disconnected()
        _ = player.commit { library in
            for book in library.books.keys {
                library.books[book]?.question = nil
                library.books[book]?.proposal = nil
            }
        }
        updateQuestions()
    }

    static let kinds = MacTransfer.kinds.union([
        LinkMessage.Kind.state, LinkMessage.Kind.stateAck, LinkMessage.Kind.stateGet, LinkMessage.Kind.resolve,
        LinkMessage.Kind.syncSet, LinkMessage.Kind.syncApplied, LinkMessage.Kind.refused,
    ])

    /// False when the message is damaged, so the connection has to close.
    func handle(_ message: LinkMessage) -> Bool {
        guard isConnected else { return true }
        if let state = message.body.state {
            guard state.isValid(hashes: state.book.flatMap { player.library.books[$0]?.hashes }) else { return false }
        }
        if let isValid = transfer.handle(message) { return isValid }
        switch message.type {
        case LinkMessage.Kind.state:
            guard let state = message.body.state else { return false }
            received(state, re: message.re)
        case LinkMessage.Kind.stateAck:
            guard let book = message.body.book, let basis = message.body.basis else { return false }
            acknowledged(book, basis)
        case LinkMessage.Kind.stateGet: sendOpenState(re: message.id)
        case LinkMessage.Kind.resolve:
            guard let id = message.body.conflict, let choice = message.body.choice else { return false }
            answer(id, with: choice)
        case LinkMessage.Kind.syncSet:
            guard let state = message.body.state, let basis = message.body.basis else { return false }
            receivedSync(state, basis: basis, grant: message.body.grant, id: message.id)
        case LinkMessage.Kind.syncApplied:
            guard let state = message.body.state else { return false }
            syncApplied(state, re: message.re)
        case LinkMessage.Kind.refused: syncRefused(message)
        default: break
        }
        return true
    }

    // MARK: State

    private func playerChanged(_ change: PlayerChange) {
        if [.paused, .moved, .opened].contains(change) { grant?.isVoid = true }
        if [.started, .moved, .opened].contains(change) { notice = nil }
        transfer.playerChanged(change)
        guard isConnected, change != .disturbed, !transfer.precedesExchange else { return }
        if change == .progress, let lastSent, now() - lastSent < Self.sendInterval { return }
        if change == .recognized {
            // Recognition can also finish for a book closed before it, so all of them count as changed.
            sendAllStates()
            let books = deferred
            deferred = []
            for book in books { settle(book) }
        } else {
            sendOpenState()
        }
        if change == .started, phone?.playing == true { checkPhone() }
        // The phone has closed these questions, and only the save on this Mac failed.
        for (book, theirs) in states where hasTakenProposal(theirs) { settle(book) }
        updateQuestions()
    }

    func state(of book: String?) -> BookState {
        let isOpen = book == player.openBook
        guard let record = isOpen ? player.openRecord : book.flatMap({ player.library.books[$0] }) else { return BookState() }
        return BookState(
            record, book: book, open: isOpen, playing: isOpen && player.isPlaying, nowMs: wallMs,
            durationsMs: isOpen ? player.durationsMs : [])
    }

    private func sendState(of book: String?, re: String? = nil) {
        send?(LinkMessage(type: LinkMessage.Kind.state, re: re, body: .init(state: state(of: book))))
    }

    private func sendAllStates() {
        for book in player.library.books.keys where book != player.openBook { sendState(of: book) }
        sendOpenState()
    }

    private func sendOpenState(re: String? = nil) {
        lastSent = now()
        sendState(of: player.openBook, re: re)
    }

    /// A state that came with a message of a transfer.
    func remember(_ state: BookState) {
        if state.open { phone = state }
        if let book = state.book { states[book] = state }
    }

    /// The transfer no longer holds the states of both devices apart.
    func transferEnded(of book: String?, startsExchange: Bool) {
        guard isConnected else { return }
        if startsExchange { sendAllStates() }
        for book in startsExchange ? Array(states.keys) : book.map({ [$0] }) ?? [] { settle(book) }
    }

    /// Something about this book already waits for the phone.
    func isBusy(with book: String) -> Bool { command != nil || awaiting[book] != nil }

    /// An open question, or changes that need one.
    func needsQuestion(_ book: String?, _ mine: BookState, _ theirs: BookState) -> Bool {
        book.flatMap { player.library.books[$0]?.question } != nil
            || (mine.revision.compared(to: theirs.revision) == .independent && judge(mac: mine, phone: theirs) == .ask)
    }

    func received(_ state: BookState, re: String?) {
        if state.open { phone = state }
        else if let book = state.book, phone?.book == book { phone = nil }
        if notice == .pausedForPhone, phone?.playing != true { notice = nil }
        let book = state.book
        let isReply = book.map { awaiting[$0] != nil && awaiting[$0] == re } == true
        if let book, isReply {
            awaiting[book] = nil
            // The Mac repeats an answer by itself only when the phone's state has changed.
            if state.revision == player.library.books[book]?.proposal?.basis || hasTakenProposal(state) { choices[book] = nil }
        }
        if re != nil, re == liveCheck {
            liveCheck = nil
            if state.playing, player.isPlaying {
                player.pause()
                notice = .pausedForPhone
            }
        } else if state.playing, player.isPlaying {
            // Only the answer about growing time proves that pausing here leaves sound on the phone.
            return checkPhone()
        }
        guard let book else { return }
        log(state)
        // The phone answers `RESOLVED` with a state, and an earlier one may still be on its way.
        guard awaiting[book] == nil else { return }
        states[book] = state
        settle(book, isReply: isReply)
    }

    /// The phone took this Mac's state, so it now stands in the same place.
    private func acknowledged(_ book: String, _ revision: Revision) {
        guard var taken = states[book], player.library.books[book]?.revision == revision,
              taken.revision.compared(to: revision) == .older else { return }
        let mine = state(of: book)
        (taken.revision, taken.cycle, taken.place, taken.furthest) = (mine.revision, mine.cycle, mine.place, mine.furthest)
        states[book] = taken
        if phone?.book == book { phone = taken }
    }

    private func checkPhone() {
        guard liveCheck == nil, send != nil else { return }
        let message = LinkMessage(type: LinkMessage.Kind.stateGet)
        liveCheck = message.id
        send?(message)
    }

    /// Compares the saved state with the phone's and applies the rules of `KONTRAKT.md`.
    private func settle(_ book: String, isReply: Bool = false) {
        defer { updateQuestions() }
        guard let theirs = states[book], command?.book != book, awaiting[book] == nil, !transfer.holds(book) else { return }
        guard !player.isRecognizing else {
            deferred.insert(book)
            return
        }
        // The files were not known yet when the state came.
        guard theirs.isValid(hashes: player.library.books[book]?.hashes) else { return }
        guard book != player.openBook || player.capture() else { return notSaved(book) }
        let me = player.library.installation
        guard var mine = player.library.books[book] else {
            // Kept for the day when the same files are opened here.
            save(book, ack: theirs) { record in
                record = BookRecord(pausedAtMs: self.wallMs)
                record?.adopt(theirs, by: me, nowMs: self.wallMs, durationsMs: [])
                record?.adoptRate(theirs)
            }
            return
        }
        guard settleRate(book, theirs) else { return }
        mine = player.library.books[book] ?? mine

        var lostToPhone = false
        if let proposal = mine.proposal {
            if hasTakenProposal(theirs) {
                let isListening = isPlaying(book)
                let hasMoved = mine.revision != proposal.macRevision || isListening
                let keepsPlace = theirs.revision == proposal.state.revision && proposal.winner == .mac && hasMoved
                    && mine.cycle == proposal.state.cycle
                lostToPhone = proposal.winner == .phone
                guard change(book, { record in
                    record.proposal = nil
                    record.question = nil
                    if keepsPlace { record.keepPlace(after: theirs, by: me) }
                }) else { return }
                choices[book] = nil
                if notice == .refused(.conflict) { notice = nil }
                if keepsPlace { return sendState(of: book) }
            } else {
                guard change(book, { $0.proposal = nil }) else { return }
                // The phone is busy or its disk refused. Its next state starts this again.
                if isReply, theirs.revision == proposal.basis { return }
            }
            mine = player.library.books[book] ?? mine
        }

        let order = mine.revision.compared(to: theirs.revision)
        if mine.question != nil {
            switch order {
            case .independent:
                if let choice = choices[book] { propose(choice, book, theirs, choice: choice) } else { ask(book, theirs) }
            case .older: propose(.phone, book, theirs)
            case .newer, .equal: propose(.mac, book, theirs)
            }
            return
        }
        switch order {
        case .equal: acknowledge(theirs)
        case .newer:
            acknowledge(theirs)
            sendState(of: book)
        case .older where !isPlaying(book):
            save(book, ack: theirs) {
                $0?.adopt(theirs, joint: lostToPhone, by: me, nowMs: self.wallMs, durationsMs: self.durations(of: book))
            }
        case .older, .independent:
            // Listening here is a change of its own, also before its first periodic save.
            if order == .older {
                guard change(book, { $0.touch(by: me) }) else { return }
            }
            switch judge(mac: state(of: book), phone: theirs) {
            case .ask:
                guard change(book, { $0.question = UUID().uuidString }) else { return }
                ask(book, theirs)
            case .phone: propose(.phone, book, theirs)
            case .mac, .merge: propose(.mac, book, theirs)
            }
        }
    }

    /// False when the disk refused.
    private func settleRate(_ book: String, _ theirs: BookState) -> Bool {
        guard let mine = player.library.books[book] else { return true }
        switch mine.rateRevision.compared(to: theirs.rateRevision) {
        case .equal, .newer: return true
        case .older: return change(book) { $0.adoptRate(theirs) }
        case .independent:
            let me = player.library.installation
            guard change(book, { $0.joinRate(theirs, by: me) }) else { return false }
            sendState(of: book)
            return true
        }
    }

    // MARK: Conflicts

    private func hasTakenProposal(_ theirs: BookState) -> Bool {
        guard let proposal = theirs.book.flatMap({ player.library.books[$0]?.proposal }) else { return false }
        let me = player.library.installation
        return theirs.revision[me] == proposal.state.revision[me]
    }

    private func propose(_ winner: Side, _ book: String, _ theirs: BookState, choice: Side? = nil) {
        if choice == .phone, isPlaying(book) { player.pause() }
        let mine = state(of: book)
        let me = player.library.installation
        var result: BookState?
        guard change(book, { result = $0.propose(winner, phone: theirs, mac: mine, by: me) }), let result else { return }
        let message = LinkMessage(
            type: LinkMessage.Kind.resolved,
            body: .init(
                state: result, basis: theirs.revision, conflict: player.library.books[book]?.question, choice: choice))
        awaiting[book] = message.id
        send?(message)
    }

    private func ask(_ book: String, _ theirs: BookState) {
        guard let id = player.library.books[book]?.question, asked.insert(id).inserted else { return }
        send?(LinkMessage(
            type: LinkMessage.Kind.conflict, body: .init(state: state(of: book), phoneState: theirs, conflict: id)))
    }

    /// The first answer counts, from either device.
    public func answer(_ id: String, with choice: Side) {
        guard isConnected, let question = questions.first(where: { $0.id == id }), !question.isAnswered else { return }
        choices[question.book] = choice
        settle(question.book)
    }

    private func updateQuestions() {
        questions = !isConnected ? [] : player.library.books.compactMap { book, record in
            guard let id = record.question, let phone = states[book] else { return nil }
            return Question(id: id, book: book, mac: state(of: book), phone: phone, isAnswered: choices[book] != nil || hasTakenProposal(phone))
        }
        .sorted { ($0.book == player.openBook ? 0 : 1, $0.id) < ($1.book == player.openBook ? 0 : 1, $1.id) }
    }

    // MARK: Synchronizuj, sender

    /// Sets this Mac's place on the phone.
    public func sync() {
        guard isConnected, !isSyncing, !transfer.isActive, let book = player.openBook else { return }
        guard awaiting[book] == nil else { return notice = .busy }
        guard player.capture() else { return notice = .storage }
        notice = nil
        start(Command(id: UUID().uuidString, book: book, sent: state(of: book)))
    }

    /// The user agreed to interrupt listening on the phone.
    public func confirm() {
        guard needsConfirmation, let old = command, player.capture() else { return cancel() }
        start(Command(id: UUID().uuidString, book: old.book, sent: state(of: old.book), grant: old.grant))
    }

    public func cancel() {
        finishCommand(nil)
    }

    private func start(_ next: Command) {
        command = next
        isSyncing = true
        needsConfirmation = false
        send?(LinkMessage(
            type: LinkMessage.Kind.syncSet, id: next.id,
            body: .init(state: next.sent, basis: states[next.book]?.revision ?? Revision(), grant: next.grant)))
        wait(Self.answerTime, then: .noAnswer)
    }

    private func wait(_ time: Duration, then notice: Notice?) {
        timeout?.cancel()
        timeout = Task { [weak self] in
            try? await Task.sleep(for: time, clock: .continuous)
            guard !Task.isCancelled else { return }
            self?.finishCommand(notice)
        }
    }

    private func finishCommand(_ notice: Notice?) {
        timeout?.cancel()
        let book = command?.book
        command = nil
        isSyncing = false
        needsConfirmation = false
        if let notice { self.notice = notice }
        if let book, isConnected { settle(book) }
    }

    private func syncApplied(_ state: BookState, re: String?) {
        guard let book = state.book else { return }
        guard let done = command, done.id == re, done.book == book else { return received(state, re: nil) }
        let me = player.library.installation
        guard book != player.openBook || player.capture() else { return finishCommand(.storage) }
        let isUnchanged = !isPlaying(book) && player.library.books[book]?.revision == done.sent.revision
        let isSaved = change(book) {
            if isUnchanged {
                $0.adopt(state, by: me, nowMs: self.wallMs, durationsMs: self.durations(of: book))
            } else {
                $0.keepPlace(after: state, by: me)
            }
        }
        if state.open { phone = state }
        states[book] = state
        if isSaved, !isUnchanged { sendState(of: book) }
        finishCommand(isSaved ? .setOnPhone : .storage)
    }

    private func syncRefused(_ message: LinkMessage) {
        guard var old = command, old.id == message.re else { return }
        let reason = message.body.reason.flatMap(SyncRefusal.init)
        if let state = message.body.state, state.book == old.book {
            states[old.book] = state
            if state.open { phone = state }
        }
        switch reason {
        case .active where message.body.grant != nil:
            old.grant = message.body.grant
            command = old
            isSyncing = false
            needsConfirmation = true
            wait(Self.grantTime, then: .refused(.grantExpired))
        case .stale where old.attempts < 3:
            guard player.capture() else { return finishCommand(.storage) }
            start(Command(id: UUID().uuidString, book: old.book, sent: state(of: old.book), attempts: old.attempts + 1))
        default: finishCommand(.refused(reason))
        }
    }

    // MARK: Synchronizuj, receiver

    private func receivedSync(_ theirs: BookState, basis: Revision, grant token: String?, id: String) {
        if let result = player.library.results[id] { return reply(result, to: id) }
        // The disk decides last, so nothing is answered as applied before it is saved.
        guard player.capture() else { return reply(SyncResult(refusal: .storage, state: nil, atMs: wallMs), to: id) }
        let copy = player.library.match(theirs)
        let book = copy == .same ? theirs.book : player.openBook
        let mine = state(of: book)
        let refusal = transfer.isActive ? .busy : syncRefusal(
            recognizing: player.isRecognizing, copy: copy, question: needsQuestion(book, mine, theirs), playing: mine.playing,
            grant: check(token, book), basisIsCurrent: basis == mine.revision)
        if let refusal {
            refuse(refusal, mine, id, grant: refusal == .active ? book.map(makeGrant) : nil)
            if refusal == .conflict, let book, awaiting[book] == nil {
                states[book] = theirs
                settle(book)
            }
            return
        }
        guard let book else { return }
        self.grant = nil
        if mine.playing { player.pause() }
        let me = player.library.installation
        let isSaved = player.commit { library in
            library.books[book]?.set(theirs, by: me, nowMs: self.wallMs)
            guard let record = library.books[book] else { return }
            let state = BookState(
                record, book: book, open: mine.open, playing: false, nowMs: self.wallMs, durationsMs: self.durations(of: book))
            library.keep(SyncResult(state: state, atMs: self.wallMs), for: id)
        }
        guard isSaved, let result = player.library.results[id] else {
            notice = .storage
            return reply(SyncResult(refusal: .storage, state: nil, atMs: wallMs), to: id)
        }
        notice = .setByPhone
        reply(result, to: id)
        updateQuestions()
    }

    private func check(_ token: String?, _ book: String?) -> GrantCheck {
        guard let token else { return .none }
        guard let grant, grant.token == token, grant.book == book, !grant.isVoid else { return .void }
        return now() < grant.deadline ? .valid : .expired
    }

    private func makeGrant(_ book: String) -> String {
        let token = UUID().uuidString
        grant = Grant(token: token, book: book, deadline: now() + Self.grantTime)
        return token
    }

    /// Saved too, so a repeated command cannot succeed later, for example after the missing book is opened.
    private func refuse(_ reason: SyncRefusal, _ mine: BookState, _ id: String, grant: String? = nil) {
        let result = SyncResult(refusal: reason, state: mine, grant: grant, atMs: wallMs)
        _ = player.commit { $0.keep(result, for: id) }
        reply(result, to: id)
    }

    private func reply(_ result: SyncResult, to id: String) {
        send?(LinkMessage(
            type: result.refusal == nil ? LinkMessage.Kind.syncApplied : LinkMessage.Kind.refused, re: id,
            body: .init(reason: result.refusal?.rawValue, state: result.state, grant: result.grant)))
    }

    // MARK: Helpers

    var wallMs: Int64 { Int64((Date.now.timeIntervalSince1970 * 1000).rounded()) }

    private func isPlaying(_ book: String) -> Bool { player.isPlaying && player.openBook == book }

    func durations(of book: String) -> [Int64?] { book == player.openBook ? player.durationsMs : [] }

    private func change(_ book: String, _ edit: (inout BookRecord) -> Void) -> Bool {
        let isSaved = player.commit { library in
            guard var record = library.books[book] else { return }
            edit(&record)
            library.books[book] = record
        }
        if !isSaved { notSaved(book) }
        return isSaved
    }

    /// An answer that was not saved has to be given again, so the phone gets the question once more too.
    private func notSaved(_ book: String) {
        notice = .storage
        guard choices.removeValue(forKey: book) != nil, let id = player.library.books[book]?.question,
              let theirs = states[book] else { return }
        asked.remove(id)
        ask(book, theirs)
    }

    private func save(_ book: String, ack state: BookState, _ edit: (inout BookRecord?) -> Void) {
        if player.commit({ edit(&$0.books[book]) }) { acknowledge(state) } else { notice = .storage }
    }

    /// Sent only when this Mac's disk holds everything the phone reported.
    private func acknowledge(_ state: BookState) {
        send?(LinkMessage(type: LinkMessage.Kind.stateAck, body: .init(basis: state.revision, book: state.book)))
    }

    private func log(_ state: BookState) {
        guard state.open, state.book == player.openBook, let theirs = state.globalMs,
              let mine = globalPosition(durationsMs: player.durationsMs, at: state.place), abs(mine - theirs) > 100 else { return }
        Self.log.notice("Global time differs by \(mine - theirs) ms in track \(state.place.track)")
    }
}
