import Foundation

/// The body of `STATE`. It never contains file names or paths.
public struct BookState: Codable, Equatable, Sendable {
    /// Fingerprint of the copy, which also stands for the edition until there is a library. Nil while files are hashed.
    public var book: String?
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
    public var ratePercent = 100
    public var rateRevision = Revision()
    public var playing = false

    /// The player without a book.
    public init() {}

    public init(_ record: BookRecord, book: String?, open: Bool, playing: Bool, nowMs: Int64, durationsMs: [Int64?] = []) {
        self.book = book
        self.open = open
        cycle = record.cycle
        revision = record.revision
        trackHash = record.hashes.flatMap { $0.indices.contains(record.place.track) ? $0[record.place.track] : nil }
        place = record.place
        globalMs = globalPosition(durationsMs: durationsMs, at: record.place)
        furthest = record.furthest
        interruption = record.interruption
        pausedMs = playing ? 0 : max(0, nowMs - record.pausedAtMs)
        ratePercent = record.ratePercent
        rateRevision = record.rateRevision
        self.playing = playing
    }

    /// Checks everything a damaged or hostile message could break. `hashes` are the files of the same copy, if known.
    public func isValid(hashes: [String]?) -> Bool {
        let places = [place, furthest] + (interruption.map { [$0] } ?? [])
        return places.allSatisfy { place in
            (0..<100_000).contains(place.track) && (0...longestMs).contains(place.offsetMs)
                && hashes.map { place.track < $0.count } != false
        }
            && (hashes == nil || trackHash == nil || trackHash == hashes?[place.track])
            && (0...longestMs).contains(pausedMs) && (50...300).contains(ratePercent)
            && (1...64).contains(cycle.utf8.count) && book.map { $0.utf8.count == 64 } != false
            && [revision, rateRevision].allSatisfy { revision in
                revision.counters.count <= 100
                    && revision.counters.allSatisfy { (1...64).contains($0.key.utf8.count) && (0...longestMs).contains($0.value) }
            }
    }
}

/// Far beyond any book, pause or counter, and still safe to add up.
private let longestMs: Int64 = 1 << 50
