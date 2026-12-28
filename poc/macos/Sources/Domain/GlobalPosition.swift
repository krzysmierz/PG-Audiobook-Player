public struct TrackPosition: Codable, Hashable, Comparable, Sendable {
    public static let start = TrackPosition(track: 0, offsetMs: 0)

    public let track: Int
    public let offsetMs: Int64

    public init(track: Int, offsetMs: Int64) {
        self.track = track
        self.offsetMs = offsetMs
    }

    public static func < (a: Self, b: Self) -> Bool { (a.track, a.offsetMs) < (b.track, b.offsetMs) }
}

/// Nil when a preceding duration is unknown or the position lies outside the track list.
public func globalPosition(durationsMs: [Int64?], at position: TrackPosition) -> Int64? {
    guard durationsMs.indices.contains(position.track), position.offsetMs >= 0 else { return nil }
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

/// Nil when any duration is unknown.
public func bookEnd(durationsMs: [Int64?]) -> Int64? {
    guard let last = durationsMs.last, let last else { return nil }
    return globalPosition(durationsMs: durationsMs, at: TrackPosition(track: durationsMs.count - 1, offsetMs: last))
}

/// Global target limited to the known book. Nil when the skip would not move the position.
public func skipTarget(durationsMs: [Int64?], from position: TrackPosition, byMs delta: Int64) -> Int64? {
    guard let global = globalPosition(durationsMs: durationsMs, at: position) else { return nil }
    let limit = bookEnd(durationsMs: durationsMs).map { max($0, global) } ?? .max
    let target = min(max(0, global + delta), limit)
    return target == global ? nil : target
}
