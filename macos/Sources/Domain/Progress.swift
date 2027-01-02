private let bigJumpMs: Int64 = 5 * 60_000
private let listenedAfterJumpMs: Int64 = 30_000

/// What counts as listened in the current cycle (D-07). A jump lands on its own only after the user listens there, and
/// a big one, more than 5 min past the furthest progress, after 30 s without a break or a confirmation.
public struct Progress: Equatable, Sendable {
    public private(set) var furthest: TrackPosition
    public private(set) var needsConfirmation = false
    /// Where the current stretch of listening began.
    private var anchor: TrackPosition
    /// The furthest progress before the first of the jumps not yet followed by 30 s of listening.
    private var base: TrackPosition?

    public init(furthest: TrackPosition, anchor: TrackPosition) {
        self.furthest = furthest
        self.anchor = anchor
    }

    /// A place past the furthest progress was left there by a jump.
    public static func restored(furthest: TrackPosition, place: TrackPosition, durationsMs: [Int64?]) -> Progress {
        var progress = Progress(furthest: furthest, anchor: furthest)
        progress.jump(to: place, durationsMs)
        return progress
    }

    public mutating func listen(to position: TrackPosition, _ durationsMs: [Int64?]) {
        guard position > anchor else { return }
        let isEnough = (distanceMs(anchor, position, durationsMs) ?? position.offsetMs) >= listenedAfterJumpMs
        if needsConfirmation, !isEnough { return }
        furthest = max(furthest, position)
        if isEnough { base = nil }
        needsConfirmation = false
    }

    /// The other device has listened up to here.
    public mutating func reach(_ place: TrackPosition) { furthest = max(furthest, place) }

    /// A pause, also with an automatic rewind, starts the 30 s again.
    public mutating func resume(at position: TrackPosition) { anchor = position }

    public mutating func jump(to position: TrackPosition, _ durationsMs: [Int64?]) {
        let from = base ?? furthest
        self = Progress(furthest: furthest, anchor: position)
        guard position > from else { return }
        base = from
        needsConfirmation = (distanceMs(from, position, durationsMs) ?? .max) > bigJumpMs
    }

    public mutating func fit(_ durationsMs: [Int64?]) {
        (furthest, anchor, base) = (furthest.fitted(to: durationsMs), anchor.fitted(to: durationsMs), base?.fitted(to: durationsMs))
    }

    public mutating func accept(_ position: TrackPosition) { self = Progress(furthest: max(furthest, position), anchor: position) }
}
