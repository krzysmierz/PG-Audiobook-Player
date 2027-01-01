import Foundation

/// What a file says about itself.
public struct Tags: Codable, Equatable, Sendable {
    public var title, album, author, narrator: String?
    public var year: Int?
    public var language: String?
    public var disc, track: Int?

    public init(
        title: String? = nil, album: String? = nil, author: String? = nil, narrator: String? = nil, year: Int? = nil,
        language: String? = nil, disc: Int? = nil, track: Int? = nil
    ) {
        (self.title, self.album, self.author, self.narrator) = (title, album, author, narrator)
        (self.year, self.language, self.disc, self.track) = (year, language, disc, track)
    }
}

public struct BookDescription: Codable, Equatable, Sendable {
    public var title: String
    public var author, narrator, language: String?
    public var year: Int?
}

/// A tag counts only when no other file of the book says something else. `name` comes from the folder or the file.
public func describeBook(_ name: String, _ files: [Tags]) -> BookDescription {
    func agreed<T: Hashable>(_ field: (Tags) -> T?) -> T? {
        let values = Set(files.compactMap(field))
        return values.count == 1 ? values.first : nil
    }
    func text(_ field: (Tags) -> String?) -> String? { agreed { field($0)?.trimmed } }
    let title = text(\.album) ?? (files.count == 1 ? text(\.title) : nil)
    return BookDescription(
        title: title ?? name, author: text(\.author), narrator: text(\.narrator), language: text(\.language), year: agreed(\.year))
}

public struct FileChapter: Codable, Equatable, Sendable {
    public let title: String?
    public let startMs: Int64

    public init(title: String?, startMs: Int64) {
        self.title = title
        self.startMs = startMs
    }
}

public struct ChapterStart: Codable, Equatable, Sendable {
    public let title: String
    public let place: TrackPosition

    public init(title: String, place: TrackPosition) {
        self.title = title
        self.place = place
    }
}

public struct ChapterSource: Sendable {
    let path: String
    let tags: Tags
    let chapters: [FileChapter]

    public init(path: String, tags: Tags, chapters: [FileChapter]) {
        self.path = path
        self.tags = tags
        self.chapters = chapters
    }
}

/// Chapters embedded in the files, or the titles of the files when each has its own. Empty when the files say nothing,
/// and then every file is a part of its own. `unnamed` gives a name to the chapter with this number.
public func chaptersOf(_ files: [ChapterSource], unnamed: (Int) -> String) -> [ChapterStart] {
    let titles = files.map(\.tags.title?.trimmed)
    var starts: [(title: String?, place: TrackPosition)] = []
    if files.contains(where: { !$0.chapters.isEmpty }) {
        for (track, file) in files.enumerated() {
            if file.chapters.isEmpty { starts.append((titles[track] ?? fileTitle(file.path), TrackPosition(track: track, offsetMs: 0))) }
            var known = Set<Int64>()
            for chapter in file.chapters.stablySorted(by: \.startMs) where known.insert(chapter.startMs).inserted {
                starts.append((chapter.title?.trimmed, TrackPosition(track: track, offsetMs: chapter.startMs)))
            }
        }
    } else if files.count > 1, !titles.contains(nil), Set(titles).count == files.count {
        starts = titles.enumerated().map { ($1, TrackPosition(track: $0, offsetMs: 0)) }
    }
    return starts.enumerated().map { ChapterStart(title: $1.title ?? unnamed($0 + 1), place: $1.place) }
}

extension String {
    /// Nil when nothing is left.
    public var trimmed: String? {
        let text = trimmingCharacters(in: .whitespacesAndNewlines)
        return text.isEmpty ? nil : text
    }
}

extension Sequence {
    func stablySorted<Key: Comparable>(by key: (Element) -> Key) -> [Element] {
        enumerated().map { (key($1), $0, $1) }.sorted { ($0.0, $0.1) < ($1.0, $1.1) }.map(\.2)
    }
}
