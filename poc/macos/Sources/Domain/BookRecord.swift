import CryptoKit
import Foundation

/// Both devices start here, so listening offline before the first connection does not look like two different cycles.
public let firstCycle = "1"

/// The end of a file can be reported a fraction of a millisecond early, which is not a change made by the user.
private let samePlaceMs: Int64 = 100
private let significantMs: Int64 = 60_000
private let listenedAfterJumpMs: Int64 = 30_000
private let historyMs: Int64 = 90 * 24 * 3_600_000
private let resultsMs: Int64 = 7 * 24 * 3_600_000

/// Identity of a local copy: SHA-256 of its file hashes in order. Nil until every file has been hashed.
public func copyFingerprint(_ hashes: [String?]) -> String? {
    let known = hashes.compactMap { $0 }
    guard !known.isEmpty, known.count == hashes.count else { return nil }
    return SHA256.hash(data: Data(known.joined(separator: "\n").utf8)).map { String(format: "%02x", $0) }.joined()
}

/// `anchor` is where the current stretch of listening began. A jump past the furthest progress counts only after 30 s.
public func furthestProgress(
    _ furthest: TrackPosition, anchor: TrackPosition, position: TrackPosition, durationsMs: [Int64?]
) -> TrackPosition {
    guard position > furthest else { return furthest }
    guard anchor > furthest else { return position }
    let listened = distanceMs(anchor, position, durationsMs) ?? position.offsetMs
    return listened >= listenedAfterJumpMs ? position : furthest
}

private func distanceMs(_ a: TrackPosition, _ b: TrackPosition, _ durationsMs: [Int64?]) -> Int64? {
    if a.track == b.track { return abs(b.offsetMs - a.offsetMs) }
    guard let from = globalPosition(durationsMs: durationsMs, at: a),
          let to = globalPosition(durationsMs: durationsMs, at: b) else { return nil }
    return abs(to - from)
}

public struct HistoryEntry: Codable, Equatable, Sendable {
    public let cycle: String
    public let place, furthest: TrackPosition
    public let atMs: Int64
}

/// What a device saves about one edition. The revision covers the place, the cycle and the furthest progress.
public struct BookRecord: Codable, Equatable, Sendable {
    public private(set) var cycle = firstCycle
    public private(set) var revision = Revision()
    public private(set) var place = TrackPosition.start
    public private(set) var furthest = TrackPosition.start
    public private(set) var interruption: TrackPosition?
    public private(set) var pausedAtMs: Int64
    public private(set) var ratePercent = 100
    public private(set) var rateRevision = Revision()
    public private(set) var history: [HistoryEntry] = []
    /// The highest own counter ever used, also by a proposal that the phone did not accept.
    public private(set) var spent: Int64 = 0
    /// Hashes of the files, once the book has been opened on this device.
    public var hashes: [String]?
    /// Only on the Mac: the last result sent to the phone, and the open question about this book.
    public var proposal: Proposal?
    public var question: String?

    public init(
        place: TrackPosition = .start, furthest: TrackPosition? = nil, interruption: TrackPosition? = nil,
        pausedAtMs: Int64
    ) {
        self.place = place
        self.furthest = furthest ?? place
        self.interruption = interruption
        self.pausedAtMs = pausedAtMs
    }

    /// The other device reports places also for books not opened here yet, when the number of files is unknown.
    public func fits(tracks: Int) -> Bool {
        ([place, furthest] + (interruption.map { [$0] } ?? []) + history.flatMap { [$0.place, $0.furthest] })
            .allSatisfy { $0.track < tracks }
    }

    // MARK: Own changes

    public mutating func move(
        to place: TrackPosition, furthest: TrackPosition, interruption: TrackPosition?, pausedAtMs: Int64, by me: String
    ) {
        self.interruption = interruption
        self.pausedAtMs = pausedAtMs
        guard place.track != self.place.track || abs(place.offsetMs - self.place.offsetMs) > samePlaceMs else { return }
        self.place = place
        self.furthest = furthest
        touch(by: me)
    }

    /// The files of a reopened book are recognized only after a while. `draft` holds what happened to it until then.
    /// The saved place stays unless the user picked another one or listened for a minute.
    public mutating func reopen(
        _ draft: BookRecord, hasChosenPlace: Bool, hasChosenRate: Bool, by me: String, nowMs: Int64, durationsMs: [Int64?]
    ) {
        if hasChosenRate { setRate(draft.ratePercent, by: me) }
        let listened = distanceMs(.start, draft.place, durationsMs) ?? draft.place.offsetMs
        guard hasChosenPlace || listened >= significantMs else { return }
        if distanceMs(place, draft.place, durationsMs).map({ $0 >= significantMs }) ?? true { remember(nowMs) }
        move(
            to: draft.place, furthest: max(furthest, draft.furthest), interruption: draft.interruption,
            pausedAtMs: draft.pausedAtMs, by: me)
    }

    /// Marks the current place as a change of its own, for example when it wins over a newer one from the other device.
    public mutating func touch(by me: String) {
        spent = max(spent, revision[me]) + 1
        revision = revision.setting(me, to: spent)
    }

    public mutating func setRate(_ percent: Int, by me: String) {
        guard percent != ratePercent else { return }
        ratePercent = percent
        rateRevision = rateRevision.setting(me, to: rateRevision[me] + 1)
    }

    public mutating func startCycle(_ id: String, by me: String, nowMs: Int64) {
        remember(nowMs)
        cycle = id
        place = .start
        furthest = .start
        interruption = nil
        pausedAtMs = nowMs
        touch(by: me)
    }

    /// **Cofnij** returns to the newest place in the history. The current one takes its position there.
    public mutating func undo(by me: String, nowMs: Int64) {
        guard let last = history.popLast() else { return }
        remember(nowMs)
        furthest = last.cycle == cycle ? max(furthest, last.furthest) : last.furthest
        cycle = last.cycle
        place = last.place
        interruption = nil
        pausedAtMs = nowMs
        touch(by: me)
    }

    /// A device whose earlier changes were lost, for example in a restored copy, must not repeat their numbers.
    public mutating func forgetSpentCounters() {
        spent = 0
        proposal = nil
        question = nil
    }

    // MARK: Changes from the other device

    /// `joint` marks the result of a conflict, where the losing place always goes to the history.
    public mutating func adopt(_ state: BookState, joint: Bool = false, by me: String, nowMs: Int64, durationsMs: [Int64?]) {
        if joint ? !isSamePlace(as: state) : isFar(from: state, durationsMs) { remember(nowMs) }
        take(state, nowMs)
        let both = revision.joined(with: state.revision)
        let isOwnChange = both != state.revision
        revision = both
        spent = max(spent, revision[me])
        if isOwnChange { touch(by: me) }
    }

    /// **Synchronizuj** from the other device.
    public mutating func set(_ state: BookState, by me: String, nowMs: Int64) {
        if !isSamePlace(as: state) { remember(nowMs) }
        take(state, nowMs)
        revision = revision.joined(with: state.revision)
        touch(by: me)
    }

    /// The source's place, once the sound has started here. The speed of the source holds too, whichever change was newer.
    public mutating func transfer(_ state: BookState, by me: String, nowMs: Int64, durationsMs: [Int64?]) {
        let isIndependent = revision.compared(to: state.revision) == .independent
        if isIndependent ? !isSamePlace(as: state) : isFar(from: state, durationsMs) { remember(nowMs) }
        take(state, nowMs)
        revision = revision.joined(with: state.revision)
        touch(by: me)
        switch rateRevision.compared(to: state.rateRevision) {
        case .equal, .older: adoptRate(state)
        case .newer where ratePercent == state.ratePercent: break
        case .newer, .independent: joinRate(state, by: me)
        }
    }

    /// Accepts a joint result without leaving the place where this device is listening.
    public mutating func keepPlace(after state: BookState, by me: String) {
        if state.cycle == cycle { furthest = max(furthest, state.furthest) }
        revision = revision.joined(with: state.revision)
        touch(by: me)
    }

    public mutating func adoptRate(_ state: BookState) {
        ratePercent = state.ratePercent
        rateRevision = state.rateRevision
    }

    /// Outside a transfer only the Mac joins independent changes of the speed, so both devices end with the same number.
    public mutating func joinRate(_ state: BookState, by me: String) {
        ratePercent = state.ratePercent
        rateRevision = rateRevision.joined(with: state.rateRevision)
        rateRevision = rateRevision.setting(me, to: rateRevision[me] + 1)
    }

    /// Prepares the result of a conflict without changing the current place.
    public mutating func propose(_ winner: Side, phone: BookState, mac: BookState, by me: String) -> BookState {
        var result = winner == .mac ? mac : phone
        if mac.cycle == phone.cycle { result.furthest = max(mac.furthest, phone.furthest) }
        spent = max(spent, revision[me], phone.revision[me]) + 1
        result.revision = revision.joined(with: phone.revision).setting(me, to: spent)
        proposal = Proposal(state: result, winner: winner, macRevision: revision, basis: phone.revision)
        return result
    }

    private mutating func take(_ state: BookState, _ nowMs: Int64) {
        furthest = state.cycle == cycle ? max(furthest, state.furthest) : state.furthest
        cycle = state.cycle
        place = state.place
        interruption = state.interruption
        pausedAtMs = nowMs - state.pausedMs
    }

    private func isSamePlace(as state: BookState) -> Bool { cycle == state.cycle && place == state.place }

    private func isFar(from state: BookState, _ durationsMs: [Int64?]) -> Bool {
        guard cycle == state.cycle else { return true }
        return distanceMs(place, state.place, durationsMs).map { $0 >= significantMs } ?? true
    }

    private mutating func remember(_ nowMs: Int64) {
        guard cycle != firstCycle || place != .start || furthest != .start else { return }
        history.removeAll { nowMs - $0.atMs > historyMs }
        history.append(HistoryEntry(cycle: cycle, place: place, furthest: furthest, atMs: nowMs))
    }
}

/// A conflict result waiting for the phone. Its own counter in the phone's revision means that the phone took it.
public struct Proposal: Codable, Equatable, Sendable {
    public let state: BookState
    public let winner: Side
    public let macRevision: Revision
    public let basis: Revision
}

public enum Side: String, Codable, Sendable { case phone, mac }

/// Everything this device remembers for the other one.
public struct Library: Codable, Equatable, Sendable {
    public private(set) var installation: String
    public var books: [String: BookRecord] = [:]
    /// Answers to `SYNC_SET`, so a repeated command cannot run again.
    public private(set) var results: [String: SyncResult] = [:]
    /// Transfers received from the other device.
    public private(set) var transfers: [String: TransferRecord] = [:]
    /// The own transfer after the pause, until the other device tells whether it plays.
    public var handedOver: String?

    public init(installation: String = UUID().uuidString) { self.installation = installation }

    public init(from decoder: Decoder) throws {
        let container = try decoder.container(keyedBy: CodingKeys.self)
        installation = try container.decode(String.self, forKey: .installation)
        books = try container.decode([String: BookRecord].self, forKey: .books)
        results = try container.decode([String: SyncResult].self, forKey: .results)
        // Missing in files written before transfers existed.
        transfers = try container.decodeIfPresent([String: TransferRecord].self, forKey: .transfers) ?? [:]
        handedOver = try container.decodeIfPresent(String.self, forKey: .handedOver)
    }

    public mutating func keep(_ record: TransferRecord, for transfer: String) {
        transfers = transfers.filter { record.atMs - $0.value.atMs < resultsMs }
        transfers[transfer] = record
    }

    public mutating func keep(_ result: SyncResult, for command: String) {
        results = results.filter { result.atMs - $0.value.atMs < resultsMs }
        results[command] = result
    }

    /// Counters of the previous installation stay in the revisions, so nothing already exchanged looks new.
    public mutating func becomeNewInstallation() {
        installation = UUID().uuidString
        handedOver = nil
        for book in books.keys { books[book]?.forgetSpentCounters() }
    }
}

public struct SyncResult: Codable, Equatable, Sendable {
    public let refusal: SyncRefusal?
    public let state: BookState?
    public let grant: String?
    public let atMs: Int64

    public init(refusal: SyncRefusal? = nil, state: BookState?, grant: String? = nil, atMs: Int64) {
        self.refusal = refusal
        self.state = state
        self.grant = grant
        self.atMs = atMs
    }
}
