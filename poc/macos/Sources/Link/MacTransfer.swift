import Domain
import Foundation
import Observation

/// The Mac side of POC-05, in both roles. `OutgoingTransfer` and `IncomingTransfer` decide, this class carries it out.
@MainActor @Observable public final class MacTransfer {
    public enum Progress: Equatable, Sendable {
        case preparing, waitingForTap, startingThere
        /// The Mac is paused and does not know yet whether the phone plays.
        case unresolved
        case taking, startingHere
    }

    /// The last outcome worth telling the user.
    public enum Notice: Equatable, Sendable {
        case startedThere, startedHere, pausedForPhone
        /// The phone cannot take the book, and the Mac plays on.
        case refused(SyncRefusal?)
        case noAnswer, disconnected
        /// The phone did not start, so the Mac plays again.
        case resumed(SyncRefusal?)
        case notStarted(SyncRefusal?)
        /// The phone may have played for a moment.
        case interrupted
        case storage
        /// Taking over did not succeed here.
        case failedHere(SyncRefusal?)
        /// The phone refused to pause.
        case notReleased(SyncRefusal?)
    }

    public private(set) var progress: Progress?
    public private(set) var notice: Notice?

    @ObservationIgnored weak var sync: MacSync?
    @ObservationIgnored private let player: any SyncedPlayer
    @ObservationIgnored private let now: () -> ContinuousClock.Instant
    @ObservationIgnored private let origin: ContinuousClock.Instant
    @ObservationIgnored private var send: ((LinkMessage) -> Void)?
    @ObservationIgnored private var outgoing: OutgoingTransfer?
    /// The book and cycle being handed over. Nil after a restart.
    @ObservationIgnored private var source: BookState?
    @ObservationIgnored private var reason: SyncRefusal?
    @ObservationIgnored private var hasAsked = false
    @ObservationIgnored private var incoming: IncomingTransfer?
    /// The newest state of the source in `incoming`.
    @ObservationIgnored private var offer: BookState?
    @ObservationIgnored private var grant: String?
    /// The `START` whose last checks are running.
    @ObservationIgnored private var starting: String?
    @ObservationIgnored private var claim: (id: String, deadlineMs: Int64)?
    @ObservationIgnored private var timer: Task<Void, Never>?
    /// The next start is not an action of the user.
    @ObservationIgnored private var expectsStart = false
    @ObservationIgnored private(set) var precedesExchange = false

    private typealias Kind = LinkMessage.Kind
    static let kinds: Set<String> = [
        Kind.claim, Kind.released, Kind.take, Kind.prepare, Kind.waiting, Kind.ready, Kind.start, Kind.started, Kind.failed,
        Kind.cancel, Kind.cancelled,
    ]
    private static let claimMs: Int64 = 2_000

    init(player: any SyncedPlayer, now: @escaping () -> ContinuousClock.Instant) {
        self.player = player
        self.now = now
        origin = now()
    }

    public var isActive: Bool { outgoing != nil || incoming?.isActive == true || claim != nil }

    // MARK: Actions

    /// **Przenieś na telefon**
    public func handOver() {
        guard send != nil, !isActive, player.isPlaying else { return }
        notice = nil
        if let refusal = prepare(UUID().uuidString) { notice = refusal == .storage ? .storage : .refused(refusal) }
        update()
    }

    /// **Przejmij z telefonu**, the same as pressing play while the phone plays.
    public func takeOver() {
        guard !player.isPlaying, !playRequested() else { return }
        player.startListening()
    }

    public func cancel() {
        if claim != nil { claim = nil }
        toSource(.stopped)
        toReceiver(.closed)
        update()
    }

    /// True when the start waits for the phone.
    func playRequested() -> Bool {
        guard let sync, send != nil else { return false }
        if claim != nil || incoming?.isActive == true { return true }
        // The user may start again before the result is known.
        guard outgoing == nil, let phone = sync.phone, phone.playing else { return false }
        if let book = player.openBook, sync.isBusy(with: book) {
            notice = .failedHere(.busy)
            return true
        }
        notice = nil
        if let book = player.openBook, phone.book == book, player.capture() {
            incoming = IncomingTransfer(taking: UUID().uuidString, at: nowMs)
            offer = phone
            send(Kind.take, incoming?.id, .init(state: sync.state(of: book)))
        } else {
            sendClaim()
        }
        update()
        return true
    }

    // MARK: Connection

    /// True when a transfer has to be resolved before the states are exchanged.
    func connected(send: @escaping (LinkMessage) -> Void) -> Bool {
        self.send = send
        if outgoing == nil, let id = player.library.handedOver { outgoing = OutgoingTransfer(restored: id) }
        precedesExchange = outgoing != nil
        toSource(.connected)
        update()
        return precedesExchange
    }

    func disconnected() {
        send = nil
        precedesExchange = false
        toSource(.disconnected)
        toReceiver(.disconnected)
        if claim != nil { playHere() }
        update()
    }

    /// A start without its result ends too, because nothing of this pair may change the place any more.
    func unpaired() {
        send = nil
        claim = nil
        toSource(.disconnected)
        toReceiver(.closed)
        outgoing = nil
        precedesExchange = false
        if player.library.handedOver != nil { _ = player.commit { $0.handedOver = nil } }
        update()
    }

    /// Whether the states of this book wait for the end of a transfer.
    func holds(_ book: String) -> Bool {
        precedesExchange || (outgoing != nil && source?.book == book) || (incoming?.isActive == true && offer?.book == book)
    }

    func playerChanged(_ change: PlayerChange) {
        if change == .started, expectsStart { return expectsStart = false }
        if [.started, .moved, .opened].contains(change) { notice = nil }
        if let outgoing {
            let isPaused = outgoing.phase == .handedOver
            switch change {
            case .opened: toSource(.stopped)
            // The pause that hands the book over is not an action of the user.
            case .paused where !isPaused: toSource(.stopped)
            case .moved where !isPaused && player.openRecord?.cycle != source?.cycle: toSource(.stopped)
            case .started, .moved, .rate, .disturbed: toSource(.touched)
            default: break
            }
        }
        switch change {
        case .opened: toReceiver(.closed)
        case .started, .paused, .moved, .rate: toReceiver(.acted)
        case .disturbed: toReceiver(.disturbed)
        case .progress, .recognized: break
        }
        if change == .disturbed, claim != nil {
            claim = nil
            notice = .failedHere(nil)
        }
        update()
    }

    /// For tests that move the clock.
    public func tick() {
        toSource(.tick)
        toReceiver(.tick)
        if let claim, nowMs >= claim.deadlineMs { playHere() }
        update()
    }

    // MARK: Messages

    /// Nil when the message is not about a transfer, false when it is damaged.
    func handle(_ message: LinkMessage) -> Bool? {
        defer { update() }
        let state = message.body.state
        switch message.type {
        case Kind.claim:
            claimed(by: message.id)
            return true
        case Kind.released, Kind.refused:
            if let claim, claim.id == message.re {
                released(message)
                return true
            }
            if message.type == Kind.released { return true }
            guard message.body.transfer != nil else { return nil }
        case _ where !Self.kinds.contains(message.type): return nil
        default: break
        }
        guard let id = message.body.transfer, (1...64).contains(id.utf8.count) else { return false }
        switch message.type {
        case Kind.take:
            guard let state else { return false }
            taken(id, state)
        case Kind.prepare:
            guard let state, state.book != nil else { return false }
            offered(id, state)
        case Kind.start:
            guard let state, state.book != nil, let token = message.body.grant else { return false }
            start(id, state, token)
        case Kind.cancel: cancelled(id)
        default: answered(id, message)
        }
        return true
    }

    // MARK: Source

    /// Nil when `PREPARE` has been sent.
    private func prepare(_ id: String) -> SyncRefusal? {
        guard let sync, let book = player.openBook else { return .checking }
        guard !sync.isBusy(with: book) else { return .busy }
        guard player.capture() else { return .storage }
        let state = sync.state(of: book)
        source = state
        (reason, hasAsked) = (nil, false)
        outgoing = OutgoingTransfer(id: id, at: nowMs)
        send(Kind.prepare, id, .init(state: state))
        return nil
    }

    private func taken(_ id: String, _ theirs: BookState) {
        guard outgoing?.id != id else { return }
        // When both take over at once, the phone goes first.
        claim = nil
        let refusal: SyncRefusal? = outgoing != nil || incoming?.isActive == true ? .busy
            : !player.isPlaying ? .notPlaying
            : player.openBook != nil && theirs.book != player.openBook ? .copyDiffers : prepare(id)
        guard let refusal else { return notice = nil }
        send(Kind.refused, id, .init(reason: refusal.rawValue, state: openState))
    }

    private func answered(_ id: String, _ message: LinkMessage) {
        let state = message.body.state
        let refusal = message.body.reason.flatMap(SyncRefusal.init)
        if incoming?.id == id, message.type == Kind.refused {
            return toReceiver(.refused(refusal))
        }
        guard outgoing?.id == id else { return }
        if message.type != Kind.started { state.map { sync?.remember($0) } }
        if message.type == Kind.refused { reason = refusal }
        let plays = state?.playing == true
        switch message.type {
        case Kind.waiting: toSource(.waiting)
        case Kind.ready:
            grant = message.body.grant
            let isSame = player.isPlaying && player.openBook == source?.book && player.openRecord?.cycle == source?.cycle
            toSource(isSame ? .ready : .stopped)
        case Kind.refused: toSource(.refused(refusal), receiverPlays: plays)
        case Kind.cancelled: toSource(.cancelled, receiverPlays: plays)
        case Kind.failed: toSource(message.body.reason == "INTERRUPTED" ? .interrupted : .failed, receiverPlays: plays)
        case Kind.started:
            toSource(.started)
            // A one-sided change of the phone, unless the user has moved on here.
            state.map { sync?.received($0, re: nil) }
        default: break
        }
    }

    private func toSource(_ event: OutgoingTransfer.Event, receiverPlays: Bool = false) {
        guard let id = outgoing?.id, let effects = outgoing?.on(event, receiverPlays: receiverPlays, at: nowMs) else { return }
        for effect in effects {
            switch effect {
            case .handOver: pauseAndStart(id)
            case .cancel:
                hasAsked = true
                send(Kind.cancel, id, .init())
            case .resume: playHere()
            case .end(let end): sourceEnded(end)
            default: break
            }
        }
    }

    private func pauseAndStart(_ id: String) {
        player.pause()
        guard let sync, player.capture(), player.commit({ $0.handedOver = id }) else { return toSource(.notSaved) }
        send(Kind.start, id, .init(state: sync.state(of: source?.book), grant: grant))
    }

    private func sourceEnded(_ end: TransferEnd) {
        let book = source?.book
        // When this fails, the next connection asks again and gets the same answer.
        if player.library.handedOver != nil { _ = player.commit { $0.handedOver = nil } }
        (outgoing, source) = (nil, nil)
        notice = switch end {
        case .started: .startedThere
        case .refused: .refused(reason)
        case .noAnswer: .noAnswer
        case .disconnected: .disconnected
        case .storage: .storage
        case .resumed: .resumed(reason)
        case .notStarted: .notStarted(reason)
        case .interrupted: .interrupted
        default: nil
        }
        let startsExchange = precedesExchange
        precedesExchange = false
        sync?.transferEnded(of: book, startsExchange: startsExchange)
    }

    // MARK: Receiver

    private func offered(_ id: String, _ theirs: BookState) {
        // Its record says `starting` during the start, which would pass for one broken by a restart.
        if let incoming, incoming.isActive, incoming.id == id, incoming.phase != .taking { return }
        if let record = player.library.transfers[id] { return repeatAnswer(id, record) }
        if let incoming, incoming.isActive {
            guard incoming.phase == .taking else { return refuse(id, .busy) }
            if incoming.id != id {
                // The phone offers what the user has just asked for.
                keep(.cancelled, incoming.id)
                self.incoming = IncomingTransfer(taking: id, at: nowMs)
            }
        } else {
            guard outgoing == nil, claim == nil, !player.isPlaying, sync?.isBusy(with: theirs.book!) != true else {
                return refuse(id, .busy)
            }
            incoming = IncomingTransfer(offered: id)
        }
        offer = theirs
        sync?.remember(theirs)
        toReceiver(.offered)
        check(theirs, isSaved: player.capture()) { [weak self] refusal in
            guard let self, incoming?.id == id else { return }
            toReceiver(.checked(refusal, needsTap: false))
            update()
        }
    }

    private func start(_ id: String, _ state: BookState, _ token: String) {
        guard starting != id, !(incoming?.id == id && incoming?.phase == .starting) else { return }
        if let record = player.library.transfers[id] { return repeatAnswer(id, record) }
        guard incoming?.id == id, token == grant else { return refuse(id, .grantVoid) }
        toReceiver(.tick)
        guard incoming?.phase == .ready else { return toReceiver(.start(nil)) }
        guard keep(.starting, id) else { return toReceiver(.start(.storage)) }
        offer = state
        starting = id
        check(state, isSaved: true) { [weak self] refusal in
            guard let self, starting == id else { return }
            starting = nil
            toReceiver(.start(refusal))
            update()
        }
    }

    private func cancelled(_ id: String) {
        if incoming?.id == id, incoming?.isActive == true { return toReceiver(.cancel) }
        if let record = player.library.transfers[id] { return repeatAnswer(id, record) }
        keep(.cancelled, id)
        send(Kind.cancelled, id, .init(state: openState))
    }

    private func check(_ theirs: BookState, isSaved: Bool, _ answer: @escaping @MainActor (SyncRefusal?) -> Void) {
        let mine = sync?.state(of: theirs.book) ?? BookState()
        let refusal = prepareRefusal(
            busy: false, recognizing: player.isRecognizing, copy: player.library.match(theirs),
            isOpen: theirs.book == player.openBook, question: sync?.needsQuestion(theirs.book, mine, theirs) == true,
            saved: isSaved, device: nil)
        if let refusal { return answer(refusal) }
        player.checkReadiness(at: theirs.place, answer)
    }

    private func toReceiver(_ event: IncomingTransfer.Event) {
        guard let id = incoming?.id, let effects = incoming?.on(event, at: nowMs) else { return }
        for effect in effects {
            switch effect {
            case .waiting: send(Kind.waiting, id, .init())
            case .ready:
                grant = UUID().uuidString
                send(Kind.ready, id, .init(grant: grant))
            case .refuse(let refusal):
                reason = refusal
                keep(.refused, id, refusal)
                refuse(id, refusal)
            case .begin:
                guard let offer else { continue }
                player.begin(at: offer.place, ratePercent: offer.ratePercent) { [weak self] in
                    guard let self, incoming?.id == id else { return }
                    toReceiver(.grows)
                    update()
                }
            case .keep: toReceiver(keepBegun(id) ? .saved : .notSaved)
            case .started: send(Kind.started, id, .init(state: openState))
            case .stop: player.stopBegun()
            case .failed:
                keep(.failed, id)
                send(Kind.failed, id, .init(state: openState))
            case .interrupted:
                keep(.interrupted, id)
                send(Kind.failed, id, .init(reason: "INTERRUPTED", state: openState))
            case .cancelled:
                keep(.cancelled, id)
                send(Kind.cancelled, id, .init(state: openState))
            case .abandon: keep(.cancelled, id)
            case .playHere: playHere()
            case .claim: sendClaim()
            case .end(let end): receiverEnded(end)
            default: break
            }
        }
    }

    private func keepBegun(_ id: String) -> Bool {
        guard let sync, let offer, let book = offer.book else { return false }
        let me = player.library.installation
        let (nowMs, durations) = (sync.wallMs, sync.durations(of: book))
        expectsStart = true
        let isKept = player.keepBegun { library in
            library.books[book]?.transfer(offer, by: me, nowMs: nowMs, durationsMs: durations)
            library.keep(TransferRecord(.started, atMs: nowMs), for: id)
        }
        expectsStart = false
        return isKept
    }

    private func receiverEnded(_ end: TransferEnd) {
        let isTaken = incoming?.isTaken == true
        // The last checks can still be running. Without this, `START` would later pass for one broken by a restart.
        if starting != nil {
            starting = nil
            if end == .expired || end == .disconnected { toReceiver(.start(nil)) }
        }
        switch end {
        case .started: notice = .startedHere
        case .storage: notice = .storage
        case .refused, .expired, .failed, .disconnected:
            if isTaken || end == .failed { notice = .failedHere(end == .refused ? reason : nil) }
        default: break
        }
        sync?.transferEnded(of: offer?.book, startsExchange: false)
    }

    /// The same ID always gets the same answer.
    private func repeatAnswer(_ id: String, _ record: TransferRecord) {
        switch record.status {
        case .started: send(Kind.started, id, .init(state: openState))
        case .refused: refuse(id, record.refusal ?? .grantVoid)
        case .cancelled: send(Kind.cancelled, id, .init(state: openState))
        case .failed: send(Kind.failed, id, .init(state: openState))
        // The app ended between the start and its result, so there may have been sound.
        case .starting, .interrupted:
            keep(.interrupted, id)
            send(Kind.failed, id, .init(reason: "INTERRUPTED", state: openState))
        }
    }

    // MARK: Claim

    /// Another book or another copy plays on the phone. It only has to pause.
    private func sendClaim() {
        let message = LinkMessage(type: Kind.claim)
        claim = (message.id, nowMs + Self.claimMs)
        send?(message)
    }

    private func released(_ message: LinkMessage) {
        let refusal = message.body.reason.flatMap(SyncRefusal.init)
        if message.type == Kind.released || refusal == .notPlaying { return playHere() }
        claim = nil
        notice = .notReleased(refusal)
    }

    private func claimed(by id: String) {
        claim = nil
        var refusal: SyncRefusal?
        if outgoing != nil || incoming?.isActive == true {
            refusal = .busy
        } else if !player.isPlaying {
            refusal = .notPlaying
        } else {
            player.pause()
            if player.capture() {
                notice = .pausedForPhone
            } else {
                refusal = .storage
                playHere()
            }
        }
        send?(LinkMessage(
            type: refusal == nil ? Kind.released : Kind.refused, re: id,
            body: .init(reason: refusal?.rawValue, state: openState)))
    }

    // MARK: Helpers

    private var nowMs: Int64 { Int64(origin.duration(to: now()) / .milliseconds(1)) }

    /// Tells about any sound here, also while the open files are being recognized.
    private var openState: BookState? {
        guard var state = sync?.state(of: player.openBook) else { return nil }
        state.playing = player.isPlaying
        return state
    }

    private func playHere() {
        claim = nil
        expectsStart = true
        player.startListening()
    }

    private func refuse(_ id: String, _ reason: SyncRefusal) {
        send(Kind.refused, id, .init(reason: reason.rawValue, state: openState))
    }

    @discardableResult private func keep(_ status: TransferRecord.Status, _ id: String, _ refusal: SyncRefusal? = nil) -> Bool {
        let record = TransferRecord(status, refusal: refusal, atMs: sync?.wallMs ?? 0)
        return player.commit { $0.keep(record, for: id) }
    }

    private func send(_ type: String, _ id: String?, _ body: LinkMessage.Body) {
        var body = body
        body.transfer = id
        send?(LinkMessage(type: type, body: body))
    }

    /// Shows the current step and waits for the next deadline.
    private func update() {
        let next: Progress? = switch (outgoing?.phase, incoming?.phase) {
        case (.preparing, _): .preparing
        case (.waiting, _): .waitingForTap
        case (.handedOver, _): hasAsked || send == nil || source == nil ? .unresolved : .startingThere
        case (_, .taking): .taking
        case (_, .checking), (_, .asking), (_, .ready), (_, .starting): .startingHere
        default: claim == nil ? nil : .taking
        }
        if progress != next { progress = next }
        timer?.cancel()
        let deadlines = [outgoing?.deadlineMs, incoming?.deadlineMs, claim?.deadlineMs].compactMap { $0 }
        guard let deadline = deadlines.min() else { return }
        timer = Task { [weak self, delay = max(0, deadline - nowMs)] in
            try? await Task.sleep(for: .milliseconds(delay), clock: .continuous)
            guard !Task.isCancelled else { return }
            self?.tick()
        }
    }
}
