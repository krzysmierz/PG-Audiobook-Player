private let backToStartMs: Int64 = 5_000

/// Chapters are global start times in order, so one can span files. Nil before the first chapter or without any.
public func chapterAt(_ chapterStartsMs: [Int64], _ globalMs: Int64) -> Int? { chapterStartsMs.lastIndex { $0 <= globalMs } }

/// After more than 5 s of a chapter the first step goes back to its start.
public func previousChapter(_ starts: [TrackPosition], _ place: TrackPosition, _ durationsMs: [Int64?]) -> TrackPosition {
    guard let current = starts.lastIndex(where: { $0 <= place }) else { return .start }
    let listened = distanceMs(starts[current], place, durationsMs) ?? place.offsetMs
    if listened > backToStartMs { return starts[current] }
    return current > 0 ? starts[current - 1] : .start
}

public func nextChapter(_ starts: [TrackPosition], _ place: TrackPosition) -> TrackPosition? { starts.first { $0 > place } }
