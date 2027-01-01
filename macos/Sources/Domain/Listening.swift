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

    private mutating func touch(by installation: String) {
        spent = max(spent, revision[installation]) + 1
        revision = revision.setting(installation, to: spent)
    }
}

extension TrackPosition {
    fileprivate func isAlmost(_ other: TrackPosition) -> Bool { track == other.track && abs(offsetMs - other.offsetMs) <= samePlaceMs }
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
