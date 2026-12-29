/// **Przenieś odtwarzanie** as two state machines, one per role. Both devices can take either role.
/// They only decide. Sound, disk, clock and messages belong to the caller, which reports back with events.

public enum TransferEffect: Equatable, Sendable, CustomStringConvertible {
    // Source
    case prepare
    /// Pause, save the place with the transfer's ID and send `START`. Answer with `notSaved` when the disk refuses.
    case handOver
    case cancel, resume
    // Receiver
    case take, waiting, ready
    case refuse(SyncRefusal)
    /// Start the sound. Answer with `grows` once the position really advances.
    case begin
    /// Save the new place. Answer with `saved` or `notSaved`.
    case keep
    case started, stop, failed, interrupted, cancelled
    /// Save that `PREPARE` with this ID comes too late.
    case abandon
    /// Comes after `end`, so the last place of the source is already taken.
    case playHere
    case claim
    case end(TransferEnd)

    public var description: String {
        switch self {
        case .refuse(let reason): "refuse \(reason.rawValue)"
        case .end(let end): "end \(end.rawValue)"
        case .prepare: "prepare"
        case .handOver: "handOver"
        case .cancel: "cancel"
        case .resume: "resume"
        case .take: "take"
        case .waiting: "waiting"
        case .ready: "ready"
        case .begin: "begin"
        case .keep: "keep"
        case .started: "started"
        case .stop: "stop"
        case .failed: "failed"
        case .interrupted: "interrupted"
        case .cancelled: "cancelled"
        case .abandon: "abandon"
        case .playHere: "playHere"
        case .claim: "claim"
        }
    }
}

public enum TransferEnd: String, Sendable {
    case started, refused, storage, disconnected
    // Source. The first two leave it playing.
    case noAnswer, stopped, resumed, notStarted, interrupted
    // Receiver
    case expired, tapExpired, failed, cancelled, playedHere, claimed
}

public struct OutgoingTransfer: Equatable, Sendable {
    public enum Phase: Sendable { case preparing, waiting, handedOver, over }

    public enum Event: Equatable, Sendable {
        case waiting, ready, notSaved
        case refused(SyncRefusal?)
        case cancelled, failed, interrupted, started
        /// The user stopped this device or opened something else.
        case stopped
        /// Any other action, a lost output, a call or sleep.
        case touched
        case disconnected, connected, tick
    }

    public let id: String
    public private(set) var phase = Phase.preparing
    /// When `tick` has something to do.
    public private(set) var deadlineMs: Int64?
    private var pausedAtMs: Int64 = 0
    private var isTouched = false

    private static let answerMs: Int64 = 10_000
    /// The receiver waits 60 s for a tap and may answer a moment later.
    private static let tapMs: Int64 = 70_000
    private static let resultMs: Int64 = 5_000
    private static let resumeMs: Int64 = 30_000

    public init(id: String, at nowMs: Int64) {
        self.id = id
        deadlineMs = nowMs + Self.answerMs
    }

    /// After a restart only the result is missing, and nothing may start by itself.
    public init(restored id: String) {
        self.id = id
        phase = .handedOver
        isTouched = true
    }

    /// `receiverPlays` covers any sound there, also of another book.
    public mutating func on(_ event: Event, receiverPlays: Bool = false, at nowMs: Int64) -> [TransferEffect] {
        switch phase {
        case .over: []
        case .preparing, .waiting: beforePause(event, nowMs)
        case .handedOver: afterPause(event, receiverPlays, nowMs)
        }
    }

    private mutating func beforePause(_ event: Event, _ nowMs: Int64) -> [TransferEffect] {
        switch event {
        case .waiting where phase == .preparing:
            phase = .waiting
            deadlineMs = nowMs + Self.tapMs
            return []
        case .ready:
            phase = .handedOver
            pausedAtMs = nowMs
            deadlineMs = nowMs + Self.resultMs
            return [.handOver]
        case .refused, .cancelled: return end(.refused)
        case .stopped: return [.cancel] + end(.stopped)
        case .disconnected: return end(.disconnected)
        case .tick where nowMs >= deadlineMs ?? .max: return [.cancel] + end(.noAnswer)
        default: return []
        }
    }

    private mutating func afterPause(_ event: Event, _ receiverPlays: Bool, _ nowMs: Int64) -> [TransferEffect] {
        switch event {
        case .started: return end(.started)
        case .interrupted: return end(.interrupted)
        case .refused, .cancelled, .failed:
            let mayResume = !isTouched && !receiverPlays && nowMs - pausedAtMs <= Self.resumeMs
            return mayResume ? [.resume] + end(.resumed) : end(.notStarted)
        case .notSaved: return [.cancel, .resume] + end(.storage)
        case .stopped, .touched: isTouched = true
        case .disconnected: deadlineMs = nil
        case .connected: return ask(nowMs)
        case .tick where nowMs >= deadlineMs ?? .max: return ask(nowMs)
        default: break
        }
        return []
    }

    private mutating func ask(_ nowMs: Int64) -> [TransferEffect] {
        deadlineMs = nowMs + Self.resultMs
        return [.cancel]
    }

    private mutating func end(_ end: TransferEnd) -> [TransferEffect] {
        phase = .over
        deadlineMs = nil
        return [.end(end)]
    }
}

public struct IncomingTransfer: Equatable, Sendable {
    public enum Phase: Sendable { case taking, checking, asking, ready, starting, expired, over }

    public enum Event: Equatable, Sendable {
        /// The other device refused `TAKE`.
        case refused(SyncRefusal?)
        /// `PREPARE` has come and this device checks itself.
        case offered
        case checked(SyncRefusal?, needsTap: Bool)
        case tapped(SyncRefusal?)
        /// `START` with the refusal found just before the sound.
        case start(SyncRefusal?)
        case grows, saved, notSaved
        case cancel
        /// A lost output, a call or sleep.
        case disturbed
        /// The user did something else than pressing play again.
        case acted
        /// The user gave up or opened another book.
        case closed
        case disconnected, tick
    }

    public let id: String
    /// The user started it here, with **Przejmij** or by pressing play.
    public let isTaken: Bool
    public private(set) var phase: Phase
    public private(set) var deadlineMs: Int64?
    private var isVoid = false

    private static let takeMs: Int64 = 2_000
    private static let tapMs: Int64 = 60_000
    private static let grantMs: Int64 = 10_000
    private static let startMs: Int64 = 3_000

    /// A transfer offered by the source.
    public init(offered id: String) {
        self.id = id
        isTaken = false
        phase = .checking
    }

    /// Send `TAKE` right after this.
    public init(taking id: String, at nowMs: Int64) {
        self.id = id
        isTaken = true
        phase = .taking
        deadlineMs = nowMs + Self.takeMs
    }

    /// Another transfer gets `BUSY`, and pressing play starts nothing on its own.
    public var isActive: Bool { phase != .expired && phase != .over }

    public mutating func on(_ event: Event, at nowMs: Int64) -> [TransferEffect] {
        if case .start(let refusal) = event { return start(refusal, nowMs) }
        switch phase {
        case .taking: return taking(event, nowMs)
        case .checking, .asking: return preparing(event, nowMs)
        case .ready: return ready(event, nowMs)
        case .starting: return starting(event, nowMs)
        case .expired, .over: return []
        }
    }

    private mutating func taking(_ event: Event, _ nowMs: Int64) -> [TransferEffect] {
        switch event {
        case .offered:
            phase = .checking
            deadlineMs = nil
            return []
        case .refused(.notPlaying): return end(.playedHere) + [.playHere]
        case .refused: return [.claim] + end(.claimed)
        case .tick where nowMs < deadlineMs ?? .max: return []
        case .tick, .disconnected: return [.abandon] + end(.playedHere) + [.playHere]
        case .closed: return [.abandon] + end(.cancelled)
        // The sound would otherwise start by itself after waking, or through the speaker.
        case .disturbed: return [.abandon] + end(.failed)
        default: return []
        }
    }

    private mutating func preparing(_ event: Event, _ nowMs: Int64) -> [TransferEffect] {
        switch event {
        case .checked(let refusal, let needsTap) where phase == .checking:
            if let refusal { return refuse(refusal) }
            guard needsTap, !isTaken else { return grant(nowMs) }
            phase = .asking
            deadlineMs = nowMs + Self.tapMs
            return [.waiting]
        case .tapped where nowMs >= deadlineMs ?? .max: return [.refuse(.tapExpired)] + end(.tapExpired)
        case .tapped(let refusal) where phase == .asking: return refusal.map { refuse($0) } ?? grant(nowMs)
        case .tick where nowMs >= deadlineMs ?? .max: return [.refuse(.tapExpired)] + end(.tapExpired)
        case .cancel: return [.cancelled] + end(.cancelled)
        case .closed: return [.refuse(.grantVoid)] + end(.cancelled)
        // A Mac woken for a transfer from the phone may change its output by itself, so only a start asked for here ends.
        case .disturbed where isTaken: return [.refuse(.grantVoid)] + end(.failed)
        case .disconnected: return end(.disconnected)
        default: return []
        }
    }

    private mutating func ready(_ event: Event, _ nowMs: Int64) -> [TransferEffect] {
        switch event {
        case .disturbed, .acted: isVoid = true
        case .closed: return [.refuse(.grantVoid)] + end(.cancelled)
        case .cancel: return [.cancelled] + end(.cancelled)
        case .disconnected: return end(.disconnected)
        case .tick where nowMs >= deadlineMs ?? .max:
            _ = end(.expired)
            phase = .expired
            return [.end(.expired)]
        default: break
        }
        return []
    }

    private mutating func start(_ refusal: SyncRefusal?, _ nowMs: Int64) -> [TransferEffect] {
        switch phase {
        case .starting: return []
        case .expired: return [.refuse(.grantExpired)]
        case .over: return [.refuse(.grantVoid)]
        case .ready where !isVoid:
            if let refusal = nowMs < deadlineMs ?? 0 ? refusal : .grantExpired { return [.refuse(refusal)] + end(.refused) }
            phase = .starting
            deadlineMs = nowMs + Self.startMs
            return [.begin]
        default: return [.refuse(.grantVoid)] + end(.refused)
        }
    }

    private mutating func starting(_ event: Event, _ nowMs: Int64) -> [TransferEffect] {
        switch event {
        case .grows: return [.keep]
        case .saved: return [.started] + end(.started)
        case .notSaved: return [.stop, .interrupted] + end(.storage)
        case .disturbed: return [.stop, .failed] + end(.failed)
        // Resuming the source now would play against the user, who has just asked for silence.
        case .acted, .closed: return [.stop, .interrupted] + end(.cancelled)
        case .tick where nowMs >= deadlineMs ?? .max: return [.stop, .failed] + end(.failed)
        default: return []
        }
    }

    private mutating func grant(_ nowMs: Int64) -> [TransferEffect] {
        phase = .ready
        deadlineMs = nowMs + Self.grantMs
        return [.ready]
    }

    /// The user asked for sound here, so a refusal that does not rule it out only pauses the other device.
    private mutating func refuse(_ reason: SyncRefusal) -> [TransferEffect] {
        isTaken && !reason.preventsPlayback ? [.refuse(reason), .claim] + end(.claimed) : [.refuse(reason)] + end(.refused)
    }

    private mutating func end(_ end: TransferEnd) -> [TransferEffect] {
        phase = .over
        deadlineMs = nil
        return [.end(end)]
    }
}

/// What the receiver remembers about an ID, so repeated and late messages never start sound again.
public struct TransferRecord: Codable, Equatable, Sendable {
    public enum Status: String, Codable, Sendable { case starting, started, failed, interrupted, refused, cancelled }

    public let status: Status
    public let refusal: SyncRefusal?
    public let atMs: Int64

    public init(_ status: Status, refusal: SyncRefusal? = nil, atMs: Int64) {
        self.status = status
        self.refusal = refusal
        self.atMs = atMs
    }
}

/// Nil when the receiver may take the book. `question` covers an open one and changes that need one. `device` is what
/// the system reports about files, output, lid and calls.
public func prepareRefusal(
    busy: Bool, recognizing: Bool, copy: CopyMatch, isOpen: Bool, question: Bool, saved: Bool, device: SyncRefusal?
) -> SyncRefusal? {
    if busy { return .busy }
    if recognizing { return .checking }
    switch copy {
    case .noCopy: return .noCopy
    case .copyDiffers: return .copyDiffers
    case .same: break
    }
    if !isOpen { return .fileUnavailable }
    if question { return .conflict }
    return saved ? device : .storage
}
