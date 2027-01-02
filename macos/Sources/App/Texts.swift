import Domain
import Foundation

let polish = Locale(identifier: "pl")

/// A text from `Localizable.strings`. The app exists only in Polish, whatever the language of the Mac.
func tr(_ key: String, _ values: any CVarArg...) -> String {
    let text = Bundle.main.localizedString(forKey: key, value: nil, table: nil)
    return values.isEmpty ? text : String(format: text, locale: polish, arguments: values)
}

func clock(_ ms: Int64) -> String {
    let seconds = ms / 1000
    let short = String(format: "%02lld:%02lld", seconds / 60 % 60, seconds % 60)
    return seconds >= 3600 ? "\(seconds / 3600):\(short)" : short
}

/// Rounded up to a minute, for the time still to listen. A fraction of a second does not count as another minute.
func duration(_ ms: Int64) -> String {
    let minutes = ((ms + 500) / 1000 + 59) / 60
    return minutes >= 60 ? tr("hours_minutes", minutes / 60, minutes % 60) : tr("minutes", minutes)
}

func rate(_ percent: Int) -> String {
    tr("rate", (Double(percent) / 100).formatted(.number.precision(.fractionLength(1...2)).locale(polish)))
}

func date(_ ms: Int64) -> String {
    let style = Date.FormatStyle(locale: polish).day().month(.wide).hour(.defaultDigits(amPM: .omitted)).minute()
    return Date(timeIntervalSince1970: Double(ms) / 1000).formatted(style)
}

/// Time in the book, or the file and the time in it while a length is missing.
func placeText(_ book: Book, _ durationsMs: [Int64?], _ place: TrackPosition) -> String {
    if !durationsMs.contains(nil), let global = globalPosition(durationsMs, place) { return clock(global) }
    return "\(tr("file_place", place.track + 1, book.tracks.count)) · \(clock(place.offsetMs))"
}

func filesText(_ count: Int) -> String { tr("files_count", count) }
func booksText(_ count: Int) -> String { tr("books_count", count) }
func foldersText(_ count: Int) -> String { tr("folders_count", count) }

/// The chapter at a place, or the file while the lengths needed for the chapter are missing.
struct BookPart: Equatable {
    let name: String
    let from: TrackPosition
    let lengthMs: Int64?

    init(_ book: Book, _ durationsMs: [Int64?], _ place: TrackPosition) {
        let index = book.chapterIndex(at: place)
        let from = index.map { book.chapterStarts[$0] } ?? .start
        let next = (index ?? -1) + 1
        let end = next < book.chapterStarts.count ? book.chapterStarts[next] : endOfBook(durationsMs)
        if let length = end.flatMap({ distanceMs(from, $0, durationsMs) }), distanceMs(from, place, durationsMs) != nil {
            name = index.map { "\($0 + 1). \(book.chapters[$0].title)" } ?? book.title
            (self.from, lengthMs) = (from, length)
        } else {
            name = tr("file_place", place.track + 1, book.tracks.count)
            (self.from, lengthMs) = (TrackPosition(track: place.track, offsetMs: 0), durationsMs[place.track])
        }
    }
}

private func endOfBook(_ durationsMs: [Int64?]) -> TrackPosition? {
    (durationsMs.last ?? nil).map { TrackPosition(track: durationsMs.count - 1, offsetMs: $0) }
}

func chapterLength(_ book: Book, _ durationsMs: [Int64?], _ index: Int) -> Int64? {
    let end = index + 1 < book.chapterStarts.count ? book.chapterStarts[index + 1] : endOfBook(durationsMs)
    return end.flatMap { distanceMs(book.chapterStarts[index], $0, durationsMs) }
}
