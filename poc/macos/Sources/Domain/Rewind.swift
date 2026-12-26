public struct RewindResult: Equatable, Sendable {
    public let positionMs: Int64
    public let interruptionMs: Int64?
}

/// All positions are global milliseconds. `boundaryMs` is the start of the chapter
/// containing the interruption point, or of its file when there are no chapters.
public func resumeAfterPause(
    positionMs: Int64, interruptionMs: Int64?, pauseMs: Int64, boundaryMs: Int64
) -> RewindResult {
    let pending = interruptionMs.flatMap { positionMs < $0 ? $0 : nil }
    let anchor = pending ?? positionMs
    let target = min(positionMs, max(boundaryMs, anchor - rewindMs(pauseMs: pauseMs)))
    return RewindResult(positionMs: target, interruptionMs: target < anchor ? anchor : nil)
}

/// Applies `resumeAfterPause` to a book. The boundary is the chapter start, possibly in an earlier file, or the file
/// start in a book without chapters. An interruption point that has been reached no longer selects the boundary.
/// Nil when the global position is unknown.
public func resumeInBook(
    durationsMs: [Int64?], position: TrackPosition, interruptionMs: Int64?, pauseMs: Int64,
    chapterStartsMs: [Int64] = []
) -> RewindResult? {
    guard let global = globalPosition(durationsMs: durationsMs, at: position) else { return nil }
    let pending = interruptionMs.flatMap { global < $0 ? $0 : nil }
    let boundary: Int64
    if chapterStartsMs.isEmpty {
        let anchorTrack = pending.flatMap { trackPosition(durationsMs: durationsMs, globalMs: $0)?.track }
        let start = TrackPosition(track: anchorTrack ?? position.track, offsetMs: 0)
        guard let fileStart = globalPosition(durationsMs: durationsMs, at: start) else { return nil }
        boundary = fileStart
    } else {
        boundary = chapterAt(chapterStartsMs: chapterStartsMs, globalMs: pending ?? global).map { chapterStartsMs[$0] } ?? 0
    }
    return resumeAfterPause(positionMs: global, interruptionMs: pending, pauseMs: pauseMs, boundaryMs: boundary)
}

func rewindMs(pauseMs: Int64) -> Int64 {
    switch pauseMs {
    case ...30_000: 0
    case ..<300_000: 3_000
    case ...3_600_000: 10_000
    default: 180_000
    }
}
