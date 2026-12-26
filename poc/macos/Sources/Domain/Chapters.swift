/// Chapters are global start times in order, so one can span files. Nil before the first chapter or without any.
public func chapterAt(chapterStartsMs: [Int64], globalMs: Int64) -> Int? {
    chapterStartsMs.lastIndex { $0 <= globalMs }
}
