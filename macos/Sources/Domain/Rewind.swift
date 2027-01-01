/// How far to go back after a pause. The user can change it on either device.
public struct RewindRule: Codable, Equatable, Sendable {
    public struct Step: Codable, Equatable, Sendable {
        public var afterMs, backMs: Int64

        public init(afterMs: Int64, backMs: Int64) {
            self.afterMs = afterMs
            self.backMs = backMs
        }
    }

    public var on = true
    /// For pauses longer than this.
    public var short = Step(afterMs: 30_000, backMs: 3_000)
    /// From this pause on.
    public var medium = Step(afterMs: 300_000, backMs: 10_000)
    /// For pauses longer than this.
    public var long = Step(afterMs: 3_600_000, backMs: 180_000)

    public init() {}

    /// A device can leave out what has the default value.
    public init(from decoder: Decoder) throws {
        self.init()
        let values = try decoder.container(keyedBy: CodingKeys.self)
        on = try values.decodeIfPresent(Bool.self, forKey: .on) ?? on
        short = try values.decodeIfPresent(Step.self, forKey: .short) ?? short
        medium = try values.decodeIfPresent(Step.self, forKey: .medium) ?? medium
        long = try values.decodeIfPresent(Step.self, forKey: .long) ?? long
    }

    public func backMs(pauseMs: Int64) -> Int64 {
        if !on || pauseMs <= short.afterMs { return 0 }
        if pauseMs > long.afterMs { return long.backMs }
        return pauseMs >= medium.afterMs ? medium.backMs : short.backMs
    }
}

public struct RewindResult: Equatable, Sendable {
    public let positionMs: Int64
    public let interruptionMs: Int64?
}

/// All positions are global milliseconds. `boundaryMs` is the start of the chapter
/// containing the interruption point, or of its file when there are no chapters.
public func resumeAfterPause(
    positionMs: Int64, interruptionMs: Int64?, pauseMs: Int64, boundaryMs: Int64, rule: RewindRule = RewindRule()
) -> RewindResult {
    let anchor = interruptionMs.flatMap { positionMs < $0 ? $0 : nil } ?? positionMs
    let target = min(positionMs, max(boundaryMs, anchor - rule.backMs(pauseMs: pauseMs)))
    return RewindResult(positionMs: target, interruptionMs: target < anchor ? anchor : nil)
}

/// Applies `resumeAfterPause` to a book. The boundary is the chapter start, possibly in an earlier file, or the file
/// start in a book without chapters. An interruption point that has been reached no longer selects the boundary.
/// Nil when the global position is unknown.
public func resumeInBook(
    _ durationsMs: [Int64?], at position: TrackPosition, interruptionMs: Int64?, pauseMs: Int64, chapterStartsMs: [Int64] = [],
    rule: RewindRule = RewindRule()
) -> RewindResult? {
    guard let global = globalPosition(durationsMs, position) else { return nil }
    let pending = interruptionMs.flatMap { global < $0 ? $0 : nil }
    let boundary: Int64
    if chapterStartsMs.isEmpty {
        let anchorTrack = pending.flatMap { trackPosition(durationsMs, $0)?.track } ?? position.track
        guard let fileStart = globalPosition(durationsMs, TrackPosition(track: anchorTrack, offsetMs: 0)) else { return nil }
        boundary = fileStart
    } else {
        boundary = chapterAt(chapterStartsMs, pending ?? global).map { chapterStartsMs[$0] } ?? 0
    }
    return resumeAfterPause(positionMs: global, interruptionMs: pending, pauseMs: pauseMs, boundaryMs: boundary, rule: rule)
}
