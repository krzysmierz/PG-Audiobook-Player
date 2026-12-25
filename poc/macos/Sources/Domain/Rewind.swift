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

func rewindMs(pauseMs: Int64) -> Int64 {
    switch pauseMs {
    case ...30_000: 0
    case ..<300_000: 3_000
    case ...3_600_000: 10_000
    default: 180_000
    }
}
