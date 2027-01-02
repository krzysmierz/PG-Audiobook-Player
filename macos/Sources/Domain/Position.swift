public struct TrackPosition: Codable, Hashable, Comparable, Sendable {
    public static let start = TrackPosition(track: 0, offsetMs: 0)

    public var track: Int
    public var offsetMs: Int64

    public init(track: Int, offsetMs: Int64) {
        self.track = track
        self.offsetMs = offsetMs
    }

    public static func < (a: Self, b: Self) -> Bool { (a.track, a.offsetMs) < (b.track, b.offsetMs) }
}

extension TrackPosition {
    /// A file can turn out shorter once it is read whole.
    public func fitted(to durationsMs: [Int64?]) -> TrackPosition {
        guard durationsMs.indices.contains(track), let end = durationsMs[track] else { return self }
        return TrackPosition(track: track, offsetMs: min(offsetMs, end))
    }
}

/// Nil when a preceding duration is unknown or the position lies outside the track list.
public func globalPosition(_ durationsMs: [Int64?], _ position: TrackPosition) -> Int64? {
    guard durationsMs.indices.contains(position.track), position.offsetMs >= 0 else { return nil }
    var sum = position.offsetMs
    for duration in durationsMs.prefix(position.track) {
        guard let duration else { return nil }
        sum += duration
    }
    return sum
}

/// Nil when the position lies outside the known part of the timeline.
public func trackPosition(_ durationsMs: [Int64?], _ globalMs: Int64) -> TrackPosition? {
    guard globalMs >= 0 else { return nil }
    var remaining = globalMs
    for (index, duration) in durationsMs.enumerated() {
        guard let duration else { return TrackPosition(track: index, offsetMs: remaining) }
        let isLast = index == durationsMs.count - 1
        if remaining < duration || (isLast && remaining == duration) { return TrackPosition(track: index, offsetMs: remaining) }
        remaining -= duration
    }
    return nil
}

/// Nil when any duration is unknown.
public func bookEnd(_ durationsMs: [Int64?]) -> Int64? {
    guard let last = durationsMs.last ?? nil else { return nil }
    return globalPosition(durationsMs, TrackPosition(track: durationsMs.count - 1, offsetMs: last))
}

/// Signed time from `a` to `b`. Nil when a file between them has an unknown duration.
public func distanceMs(_ a: TrackPosition, _ b: TrackPosition, _ durationsMs: [Int64?]) -> Int64? {
    if b < a { return distanceMs(b, a, durationsMs).map { -$0 } }
    var sum = b.offsetMs - a.offsetMs
    for track in a.track..<b.track {
        guard durationsMs.indices.contains(track), let duration = durationsMs[track] else { return nil }
        sum += duration
    }
    return sum
}

/// Walks file by file, so only the crossed files need a known duration, and stops at the start and the end of the book.
/// Nil when the skip would not move the position.
public func skipTarget(_ durationsMs: [Int64?], from position: TrackPosition, byMs delta: Int64) -> TrackPosition? {
    var (track, offset) = (position.track, position.offsetMs + delta)
    while offset < 0 {
        if track > 0, let previous = durationsMs[track - 1] {
            track -= 1
            offset += previous
        } else {
            offset = 0
        }
    }
    while delta > 0, durationsMs.indices.contains(track), let duration = durationsMs[track], offset >= duration {
        if track == durationsMs.count - 1 {
            offset = min(offset, track == position.track ? max(duration, position.offsetMs) : duration)
            break
        }
        offset -= duration
        track += 1
    }
    let target = TrackPosition(track: track, offsetMs: offset)
    return target == position ? nil : target
}
