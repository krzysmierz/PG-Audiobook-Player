import Foundation

/// Far beyond any book, pause or counter, and still safe to add up.
let longestMs: Int64 = 1 << 50
let mostTracks = 100_000

/// The body of `STATE`. It never contains file names or paths.
public struct BookState: Codable, Equatable, Sendable {
    /// Nil in the state of a player without a book that the other device could know.
    public var uid: String?
    /// Fingerprint of the files in their order. Places move only between equal ones (D-03).
    public var copy: String?
    /// Whether this is the book in the player.
    public var open = false
    public var cycle = firstCycle
    public var revision = Revision()
    public var trackHash: String?
    public var place = TrackPosition.start
    /// Only for diagnostics. The receiver computes its own.
    public var globalMs: Int64?
    public var furthest = TrackPosition.start
    public var interruption: TrackPosition?
    public var pausedMs: Int64 = 0
    public var finishedAtMs: Int64?
    public var ratePercent = 100
    public var rateRevision = Revision()
    public var playing = false

    public init() {}

    /// Checks everything that a damaged or hostile message could break. `hashes` are the files of the same copy, if known.
    public func isValid(hashes: [String]?) -> Bool {
        let places = [place, furthest] + (interruption.map { [$0] } ?? [])
        return places.allSatisfy { place in place.isValid && hashes.map { place.track < $0.count } != false }
            && (hashes == nil || trackHash == nil || trackHash == hashes?[place.track])
            && (0...longestMs).contains(pausedMs) && (50...300).contains(ratePercent) && ratePercent.isMultiple(of: 5)
            && (0...longestMs).contains(finishedAtMs ?? 0) && cycle.isValidId && uid.isHashOrNil && copy.isHashOrNil && trackHash.isHashOrNil
            && revision.isValid && rateRevision.isValid
    }
}

extension TrackPosition {
    var isValid: Bool { (0..<mostTracks).contains(track) && (0...longestMs).contains(offsetMs) }
}

extension String {
    var isValidId: Bool { (1...64).contains(utf8.count) }
    var isHash: Bool { utf8.count == 64 && utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) } }
}

extension String? {
    var isHashOrNil: Bool { self?.isHash ?? true }
}

extension Revision {
    var isValid: Bool { counters.count <= 100 && counters.allSatisfy { $0.key.isValidId && (0...longestMs).contains($0.value) } }
}

public enum Side: String, Codable, Sendable {
    case phone, mac

    public var other: Side { self == .phone ? .mac : .phone }
}

public enum Verdict: String, Sendable { case mac, phone, merge, ask }

/// Decides between independent changes of the same book. Only the Mac applies the result, the phone looks for `ask`.
public func judge(mac: BookState, phone: BookState) -> Verdict {
    if mac.cycle != phone.cycle { return .ask }
    if mac.furthest == phone.furthest { return mac.place == phone.place ? .merge : .ask }
    if phone.playing { return .phone }
    if mac.playing { return .mac }
    return mac.furthest > phone.furthest ? .mac : .phone
}

/// A conflict result waiting for the phone. Its own counter in the phone's revision means that the phone took it.
public struct Proposal: Codable, Equatable, Sendable {
    public let state: BookState
    public let winner: Side
    public let macRevision, basis: Revision
}

extension Listening {
    /// Prepares the result of a conflict. The current place stays, only the used counter is remembered.
    public mutating func propose(_ winner: Side, phone: BookState, mac: BookState, by installation: String) -> Proposal {
        let lost = winner == .mac ? phone : mac
        var result = winner == .mac ? mac : phone
        if mac.cycle == phone.cycle {
            result.furthest = max(mac.furthest, phone.furthest)
            // A finished book must not silently become unfinished. The user can still take the end back.
            result.finishedAtMs = result.finishedAtMs ?? lost.finishedAtMs
        }
        spent = max(spent, revision[installation], phone.revision[installation]) + 1
        result.revision = revision.joined(with: phone.revision).setting(installation, to: spent)
        return Proposal(state: result, winner: winner, macRevision: revision, basis: phone.revision)
    }
}

/// Reasons in `REFUSED`. `checking` means that the files of the book are still being read.
public enum SyncRefusal: String, Codable, Sendable {
    case noCopy = "NO_COPY", copyDiffers = "COPY_DIFFERS", storage = "STORAGE", active = "ACTIVE", stale = "STALE", conflict = "CONFLICT"
    case busy = "BUSY", grantExpired = "GRANT_EXPIRED", grantVoid = "GRANT_VOID", checking = "CHECKING"
}

public enum CopyMatch: Sendable { case same, noCopy, copyDiffers, checking }
public enum GrantCheck: String, Sendable { case none, valid, expired, void }

/// Nil when the receiver of `SYNC_SET` may set the place. `question` covers an open one and changes that need one.
public func syncRefusal(copy: CopyMatch, question: Bool, playing: Bool, grant: GrantCheck, basisIsCurrent: Bool) -> SyncRefusal? {
    switch (copy, grant) {
    case (.noCopy, _): .noCopy
    case (.copyDiffers, _): .copyDiffers
    case (.checking, _): .checking
    case _ where question: .conflict
    case (_, .expired): .grantExpired
    case (_, .void): .grantVoid
    case (_, .valid): nil
    case _ where playing: .active
    default: basisIsCurrent ? nil : .stale
    }
}

/// An answer to `SYNC_SET`, kept so that a repeated command cannot run again.
public struct SyncResult: Codable, Equatable, Sendable {
    public let refusal: SyncRefusal?
    public let state: BookState?
    public let grant: String?

    public init(refusal: SyncRefusal? = nil, state: BookState? = nil, grant: String? = nil) {
        (self.refusal, self.state, self.grant) = (refusal, state, grant)
    }
}

/// An open question of D-08 and, on the Mac, a result waiting for the phone.
public struct Conflict: Equatable, Sendable {
    public var question: String?
    public var proposal: Proposal?

    public init(question: String? = nil, proposal: Proposal? = nil) { (self.question, self.proposal) = (question, proposal) }

    public var isEmpty: Bool { question == nil && proposal == nil }
}

/// One edition as synchronization needs it, always with the newest listening, also when the disk does not have it yet.
public struct SyncedBook: Equatable, Sendable {
    public let uid: String
    public let copy: String?
    public let hashes: [String]
    public let durationsMs: [Int64?]
    /// Whether this device holds files of the edition, even if they cannot be reached now.
    public let hasCopy: Bool
    public var listening: Listening
    public var isOpen = false
    public var isPlaying = false
    public var conflict = Conflict()
    /// By their names.
    public let cycles: [String: PastCycle]

    public init(
        uid: String, copy: String?, hashes: [String], durationsMs: [Int64?], hasCopy: Bool, listening: Listening, conflict: Conflict = Conflict(),
        cycles: [String: PastCycle] = [:]
    ) {
        (self.uid, self.copy, self.hashes, self.durationsMs) = (uid, copy, hashes, durationsMs)
        (self.hasCopy, self.listening, self.conflict, self.cycles) = (hasCopy, listening, conflict, cycles)
    }

    public func state(nowMs: Int64) -> BookState {
        var state = BookState()
        (state.uid, state.copy, state.open, state.playing) = (uid, copy, isOpen, isPlaying)
        (state.cycle, state.revision, state.finishedAtMs) = (listening.cycle, listening.revision, listening.finishedAtMs)
        state.trackHash = hashes.indices.contains(listening.place.track) ? hashes[listening.place.track] : nil
        (state.place, state.furthest, state.interruption) = (listening.place, listening.furthest, listening.interruption)
        state.globalMs = globalPosition(durationsMs, listening.place)
        state.pausedMs = isPlaying ? 0 : max(0, nowMs - listening.pausedAtMs)
        (state.ratePercent, state.rateRevision) = (listening.ratePercent, listening.rateRevision)
        return state
    }

    public func matches(_ state: BookState) -> CopyMatch {
        !hasCopy ? .noCopy : copy == nil ? .checking : copy != state.copy ? .copyDiffers : .same
    }
}

/// What to save about one book in one transaction.
public struct SyncChange: Equatable, Sendable {
    public var listening: Listening
    public var history: [HistoryEntry]
    public var conflict: Conflict
    /// The answer to the command with this ID.
    public var outcome: SyncResult?
    public var command: String?

    public init(_ listening: Listening, history: [HistoryEntry] = [], conflict: Conflict, command: String? = nil, outcome: SyncResult? = nil) {
        (self.listening, self.history, self.conflict, self.command, self.outcome) = (listening, history, conflict, command, outcome)
    }
}

extension Listening {
    /// The place that a joint result takes away, unless nothing has ever happened there.
    public func losing(to state: BookState, nowMs: Int64) -> [HistoryEntry] {
        isUntouched || isSamePlace(as: state) ? [] : [history(nowMs: nowMs)]
    }
}

/// The Mac's reaction to a state of the phone with the same files. The Mac alone settles conflicts.
public struct MacSettlement: Equatable, Sendable {
    /// What to send about the conflict. The result of a proposal is in `change.conflict`.
    public enum Step: Equatable, Sendable { case none, ask, propose }

    public var change: SyncChange
    public var acknowledges = false
    public var answers = false
    public var step = Step.none
    /// The phone took the last result, so the question and its answer are over.
    public var isResolved = false
}

/// `choice` is the answer of the user to the open question. `isReply` marks the answer of the phone to the last result. The
/// caller has already paused the book when the user chose the phone.
public func settleOnMac(
    _ mine: SyncedBook, _ theirs: BookState, choice: Side?, isReply: Bool, newQuestion: String, me: String, nowMs: Int64
) -> MacSettlement {
    var book = mine
    var result = MacSettlement(change: SyncChange(mine.listening, conflict: mine.conflict))

    func propose(_ winner: Side) {
        let proposal = book.listening.propose(winner, phone: theirs, mac: book.state(nowMs: nowMs), by: me)
        book.conflict.proposal = proposal
        result.step = .propose
    }
    func finished() -> MacSettlement {
        (result.change.listening, result.change.conflict) = (book.listening, book.conflict)
        return result
    }

    switch book.listening.rateRevision.compared(to: theirs.rateRevision) {
    case .equal: break
    case .newer: result.answers = true
    case .older: book.listening.adoptRate(theirs)
    case .independent:
        book.listening.joinRate(theirs, by: me)
        result.answers = true
    }

    var lostToPhone = false
    if let proposal = book.conflict.proposal {
        book.conflict.proposal = nil
        if theirs.revision[me] == proposal.state.revision[me] {
            result.isResolved = true
            book.conflict.question = nil
            lostToPhone = proposal.winner == .phone
            let hasMoved = book.listening.revision != proposal.macRevision || book.isPlaying
            if theirs.revision == proposal.state.revision, proposal.winner == .mac, hasMoved, book.listening.cycle == proposal.state.cycle {
                book.listening.keepPlace(after: theirs, by: me)
                result.answers = true
                return finished()
            }
        } else if isReply, theirs.revision == proposal.basis {
            // The phone is busy or its disk refused. Its next state starts this again.
            return finished()
        }
    }

    let order = book.listening.revision.compared(to: theirs.revision)
    if book.conflict.question != nil {
        switch order {
        case .independent: if let choice { propose(choice) } else { result.step = .ask }
        case .older: propose(.phone)
        case .newer, .equal: propose(.mac)
        }
        return finished()
    }
    switch order {
    case .equal: result.acknowledges = true
    case .newer:
        result.acknowledges = true
        result.answers = true
    case .older where !book.isPlaying:
        if lostToPhone { result.change.history = book.listening.losing(to: theirs, nowMs: nowMs) }
        book.listening.adopt(theirs, past: book.cycles[theirs.cycle], by: me, nowMs: nowMs)
        result.acknowledges = true
        if book.listening.revision != theirs.revision { result.answers = true }
    case .older, .independent:
        // Listening here is a change of its own, also before its first periodic save.
        if order == .older { book.listening.touch(by: me) }
        switch judge(mac: book.state(nowMs: nowMs), phone: theirs) {
        case .ask:
            book.conflict.question = newQuestion
            result.step = .ask
        case .phone: propose(.phone)
        case .mac, .merge: propose(.mac)
        }
    }
    return finished()
}

public enum PlayerChange: Sendable {
    case progress, started, paused
    /// To another place, cycle or end of the book by the user.
    case moved, opened, rate
}

/// The player as synchronization sees it.
@MainActor public protocol SyncedPlayer: AnyObject {
    var openBook: Book? { get }
    /// With the last saved place.
    var openListening: Listening? { get }
    var isPlaying: Bool { get }
    func saveNow()
    func pause()
    /// Shows a listening on its way to the disk. Another place needs a paused player. The result takes it back when the
    /// disk refuses.
    @discardableResult func take(_ listening: Listening) -> () -> Void
}

/// The outcome of a change that has to reach the disk.
public enum Saving<Result: Sendable>: Sendable {
    case saved(Result)
    /// The disk refused, so nothing has changed.
    case refused
    /// No such book here.
    case unknown

    public var result: Result? { if case .saved(let result) = self { result } else { nil } }
    public var isRefused: Bool { if case .refused = self { true } else { false } }
}

/// What synchronization needs from the library and the player. Playback itself never waits for it.
@MainActor public protocol SyncedBooks: AnyObject {
    /// Counts the own changes in revisions.
    var installation: String { get }

    /// The book in the player with its newest place. Nil without one, or until its files have been read.
    func open() async -> SyncedBook?
    /// The book in the player at this moment, with an ID of this device for `uid(of:)`.
    var openId: Int64? { get }
    func uid(of id: Int64) async -> String?
    /// Also a book that `open` does not know.
    var isPlaying: Bool { get }
    func find(_ uid: String) async -> SyncedBook?
    /// Those with any change made by the user.
    func touched() async -> [SyncedBook]
    func openQuestions() async -> [SyncedBook]

    /// Decides and saves as one step. Without a change from `edit` nothing is written. A playing book first saves its
    /// current place.
    func change<T: Sendable>(_ uid: String, _ edit: @escaping @Sendable (SyncedBook) -> (SyncChange?, T)) async -> Saving<T>
    func pause()

    func outcome(_ command: String) async -> SyncResult?
    func keep(_ command: String, _ result: SyncResult) async

    // The shared data

    /// The last number received from each installation of the other device.
    func received() async -> [String: Int64]
    func changed(since seq: Int64) async -> SharedSeries?
    func copies() async -> [String: Copies]
    func cover(_ hash: String) async -> Data?
    func missingCovers(_ part: SharedPart) async -> [String]
    /// `false` when the disk refuses.
    func saveCover(_ hash: String, _ jpeg: Data) async -> Bool
    /// `false` when the disk refuses.
    func take(_ part: SharedPart, from installation: String) async -> Bool
    func forgetPartner() async
}
