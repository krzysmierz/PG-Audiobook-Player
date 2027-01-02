import Domain
import Foundation
import SwiftUI
import Testing
@testable import App

private let project = URL(filePath: #filePath).appending(path: "../../..").standardized

/// A missing text would show its key to the user.
@Test func everyTextExistsAndIsUsed() throws {
    let resources = project.appending(path: "Resources/pl.lproj")
    let texts = try #require(NSDictionary(contentsOf: resources.appending(path: "Localizable.strings")) as? [String: String])
    let plurals = try #require(NSDictionary(contentsOf: resources.appending(path: "Localizable.stringsdict")) as? [String: Any])
    let sources = try FileManager.default.contentsOfDirectory(at: project.appending(path: "Sources/App"), includingPropertiesForKeys: nil)
    let code = try sources.map { try String(contentsOf: $0, encoding: .utf8) }.joined()
    let known = Set(texts.keys).union(plurals.keys)
    let asked = Set(code.matches(of: /tr\("([a-z_]+)"/).map { String($0.output.1) })
    #expect(asked.subtracting(known) == [])
    #expect(known.filter { !code.contains("\"\($0)\"") } == [])
}

@Test func pluralsFollowPolishRules() throws {
    let bundle = try #require(Bundle(url: project.appending(path: "Resources")))
    let format = bundle.localizedString(forKey: "books_count", value: nil, table: nil)
    let found = [1, 2, 5, 12, 22, 25].map { String(format: format, locale: polish, $0) }
    #expect(found == ["1 książka", "2 książki", "5 książek", "12 książek", "22 książki", "25 książek"])
}

@Test func timesAreReadable() {
    #expect([0, 59_999, 3_599_000, 3_600_000, 36_061_000].map(clock) == ["00:00", "00:59", "59:59", "1:00:00", "10:01:01"])
}

@Test func partOfTheBookIsAChapterOrAFileWithoutLengths() {
    let chapters = [
        ChapterStart(title: "A", place: .start), ChapterStart(title: "B", place: TrackPosition(track: 0, offsetMs: 6_000)),
    ]
    let tracks = [Track(id: 1, path: "1", durationMs: 9_000), Track(id: 2, path: "2", durationMs: 9_000)]
    let book = Book(id: 1, title: "Lalka", tracks: tracks, embeddedChapters: chapters, listening: Listening(pausedAtMs: 0))
    // The chapter goes on in the second file.
    let part = BookPart(book, [9_000, 9_000], TrackPosition(track: 1, offsetMs: 1_000))
    #expect(part.name == "2. B" && part.from == TrackPosition(track: 0, offsetMs: 6_000) && part.lengthMs == 12_000)
    let unknown = BookPart(book, [nil, 9_000], TrackPosition(track: 1, offsetMs: 1_000))
    #expect(unknown.from == TrackPosition(track: 1, offsetMs: 0) && unknown.lengthMs == 9_000)
}

/// Some files are shorter than a step of the slider, and some have no length yet.
@Test(arguments: [nil, 0, 1, 9_000, 600_000] as [Int64?]) @MainActor func timelineTakesAnyLength(_ lengthMs: Int64?) {
    let view = NSHostingView(rootView: Timeline(name: "", valueMs: 10_000, lengthMs: lengthMs, isPreview: false) { _ in })
    view.frame = NSRect(x: 0, y: 0, width: 300, height: 60)
    view.layoutSubtreeIfNeeded()
}
