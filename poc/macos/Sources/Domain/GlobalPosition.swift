public struct TrackPosition: Equatable, Sendable {
    public let track: Int
    public let offsetMs: Int64

    public init(track: Int, offsetMs: Int64) {
        self.track = track
        self.offsetMs = offsetMs
    }
}

/// Nil when a preceding duration is unknown.
public func globalPosition(durationsMs: [Int64?], at position: TrackPosition) -> Int64? {
    var sum = position.offsetMs
    for duration in durationsMs.prefix(position.track) {
        guard let duration else { return nil }
        sum += duration
    }
    return sum
}

/// Nil when the position lies outside the known part of the timeline.
public func trackPosition(durationsMs: [Int64?], globalMs: Int64) -> TrackPosition? {
    guard globalMs >= 0 else { return nil }
    var remaining = globalMs
    for (index, duration) in durationsMs.enumerated() {
        guard let duration else { return TrackPosition(track: index, offsetMs: remaining) }
        let isLast = index == durationsMs.count - 1
        if remaining < duration || (isLast && remaining == duration) {
            return TrackPosition(track: index, offsetMs: remaining)
        }
        remaining -= duration
    }
    return nil
}
