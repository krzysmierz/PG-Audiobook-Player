/// Both devices start here, so listening offline before the first connection does not look like two different cycles.
public let firstCycle = "1"

/// The end of a file can be reported a fraction of a millisecond early, which is not a change made by the user.
private let samePlaceMs: Int64 = 100
private let significantMs: Int64 = 60_000

/// The current state of one edition. The revision covers the place, the cycle and the furthest progress.
public struct Listening: Equatable, Sendable {
    public var pausedAtMs: Int64
    public var place = TrackPosition.start
    public var furthest = TrackPosition.start
    /// The place before an automatic rewind, until it is reached again.
    public var interruption: TrackPosition?
    public var cycle = firstCycle
    public var finishedAtMs: Int64?
    public var revision = Revision()
    /// The highest own counter ever used.
    public var spent: Int64 = 0
    public var ratePercent = 100
    public var rateRevision = Revision()

    public init(pausedAtMs: Int64) { self.pausedAtMs = pausedAtMs }

    public var isUntouched: Bool { cycle == firstCycle && finishedAtMs == nil && furthest == .start && place == .start }

    public mutating func move(
        to place: TrackPosition, furthest: TrackPosition, interruption: TrackPosition?, pausedAtMs: Int64, by installation: String
    ) {
        self.interruption = interruption
        self.pausedAtMs = pausedAtMs
        if place.isAlmost(self.place), furthest.isAlmost(self.furthest) { return }
        self.place = place
        self.furthest = furthest
        touch(by: installation)
    }

    /// Not a change made by the user, so the revision stays.
    public mutating func fit(_ durationsMs: [Int64?]) {
        (place, furthest, interruption) =
            (place.fitted(to: durationsMs), furthest.fitted(to: durationsMs), interruption?.fitted(to: durationsMs))
    }

    public mutating func setRate(_ percent: Int, by installation: String) {
        guard percent != ratePercent else { return }
        ratePercent = percent
        rateRevision = rateRevision.setting(installation, to: rateRevision[installation] + 1)
    }

    public mutating func startCycle(_ id: String, by installation: String, nowMs: Int64) {
        cycle = id
        place = .start
        furthest = .start
        interruption = nil
        pausedAtMs = nowMs
        finishedAtMs = nil
        touch(by: installation)
    }

    public mutating func finish(by installation: String, nowMs: Int64) {
        guard finishedAtMs == nil else { return }
        finishedAtMs = nowMs
        touch(by: installation)
    }

    public mutating func unfinish(by installation: String) {
        guard finishedAtMs != nil else { return }
        finishedAtMs = nil
        touch(by: installation)
    }

    /// Takes over everything that the user did in another copy of the book.
    public func replaced(with other: Listening, by installation: String) -> Listening {
        var next = other
        (next.revision, next.spent, next.ratePercent, next.rateRevision) = (revision, spent, ratePercent, rateRevision)
        next.touch(by: installation)
        next.setRate(other.ratePercent, by: installation)
        return next
    }

    /// **Cofnij** from the history. The entry can be older than the end `finishedAtMs` and the progress `cycleFurthest` of its cycle.
    public mutating func undo(_ entry: HistoryEntry, finishedAtMs: Int64?, cycleFurthest: TrackPosition?, by installation: String, nowMs: Int64) {
        furthest = max(entry.furthest, (entry.cycle == cycle ? furthest : cycleFurthest) ?? entry.furthest)
        if entry.cycle != cycle { self.finishedAtMs = finishedAtMs }
        cycle = entry.cycle
        place = entry.place
        interruption = nil
        pausedAtMs = nowMs
        touch(by: installation)
    }

    // MARK: Changes from the other device

    /// The change belongs to the other device, unless this one has made another since or knows more about the cycle from `past`.
    public mutating func adopt(_ state: BookState, past: PastCycle?, by installation: String, nowMs: Int64) {
        let isOtherCycle = state.cycle != cycle
        take(state, past, nowMs)
        revision = revision.joined(with: state.revision)
        spent = max(spent, revision[installation])
        let knowsMore = isOtherCycle && (furthest != state.furthest || finishedAtMs != state.finishedAtMs)
        if revision != state.revision || knowsMore { touch(by: installation) }
    }

    /// **Synchronizuj** from the other device.
    public mutating func set(_ state: BookState, past: PastCycle?, by installation: String, nowMs: Int64) {
        take(state, past, nowMs)
        revision = revision.joined(with: state.revision)
        touch(by: installation)
    }

    /// Accepts a joint result without leaving the place where this device is listening.
    public mutating func keepPlace(after state: BookState, by installation: String) {
        if state.cycle == cycle { furthest = max(furthest, state.furthest) }
        revision = revision.joined(with: state.revision)
        touch(by: installation)
    }

    public mutating func adoptRate(_ state: BookState) { (ratePercent, rateRevision) = (state.ratePercent, state.rateRevision) }

    /// Only the Mac joins independent changes of the speed, so both devices end with the same number.
    public mutating func joinRate(_ state: BookState, by installation: String) {
        ratePercent = state.ratePercent
        rateRevision = rateRevision.joined(with: state.rateRevision)
        rateRevision = rateRevision.setting(installation, to: rateRevision[installation] + 1)
    }

    /// A new change that also covers everything in `known`.
    public mutating func outlast(_ known: Revision, by installation: String) {
        revision = revision.joined(with: known)
        touch(by: installation)
    }

    public func isSamePlace(as state: BookState) -> Bool { cycle == state.cycle && place == state.place }

    /// The other device can go back to a cycle before it has learned how that cycle ended here, in `past`.
    private mutating func take(_ state: BookState, _ past: PastCycle?, _ nowMs: Int64) {
        let past = state.cycle == cycle ? PastCycle(furthest: furthest, finishedAtMs: nil) : past
        furthest = max(state.furthest, past?.furthest ?? state.furthest)
        cycle = state.cycle
        place = state.place
        interruption = state.interruption
        pausedAtMs = nowMs - state.pausedMs
        finishedAtMs = state.finishedAtMs ?? past?.finishedAtMs
    }

    /// Marks the current place as a change of its own.
    public mutating func touch(by installation: String) {
        spent = max(spent, revision[installation]) + 1
        revision = revision.setting(installation, to: spent)
    }
}

extension TrackPosition {
    fileprivate func isAlmost(_ other: TrackPosition) -> Bool { track == other.track && abs(offsetMs - other.offsetMs) <= samePlaceMs }
}

/// What this device knows about a cycle other than the current one.
public struct PastCycle: Equatable, Sendable {
    public let furthest: TrackPosition
    public let finishedAtMs: Int64?

    public init(furthest: TrackPosition, finishedAtMs: Int64?) { (self.furthest, self.finishedAtMs) = (furthest, finishedAtMs) }
}

/// A place that **Cofnij** can return to.
public struct HistoryEntry: Equatable, Sendable {
    public var cycle: String
    public var place, furthest: TrackPosition
    public var atMs: Int64

    public init(cycle: String, place: TrackPosition, furthest: TrackPosition, atMs: Int64) {
        self.cycle = cycle
        self.place = place
        self.furthest = furthest
        self.atMs = atMs
    }
}

extension Listening {
    public func history(nowMs: Int64) -> HistoryEntry { HistoryEntry(cycle: cycle, place: place, furthest: furthest, atMs: nowMs) }
}

/// Only a move of at least a minute is worth going back to.
public func isSignificantMove(from: TrackPosition, to: TrackPosition, _ durationsMs: [Int64?]) -> Bool {
    distanceMs(from, to, durationsMs).map { abs($0) >= significantMs } ?? true
}
