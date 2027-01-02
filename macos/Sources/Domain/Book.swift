import Foundation

/// One file of an edition. `url` is nil when this device has no access to it.
public struct Track: Equatable, Sendable {
    public var id: Int64
    public var path: String
    public var durationMs: Int64?
    public var url: URL?

    public init(id: Int64, path: String, durationMs: Int64?, url: URL? = nil) {
        self.id = id
        self.path = path
        self.durationMs = durationMs
        self.url = url
    }
}

/// An edition as the player needs it. Places are indexes into `tracks`.
public struct Book: Equatable, Sendable {
    public let id: Int64
    public let title: String
    public let author, narrator, coverHash: String?
    public var tracks: [Track]
    public let embeddedChapters: [ChapterStart]
    public var listening: Listening
    /// Without chapters every file counts as one.
    public let chapters: [ChapterStart]
    public let chapterStarts: [TrackPosition]

    public init(
        id: Int64, title: String, author: String? = nil, narrator: String? = nil, coverHash: String? = nil, tracks: [Track],
        embeddedChapters: [ChapterStart] = [], listening: Listening
    ) {
        (self.id, self.title, self.author, self.narrator, self.coverHash) = (id, title, author, narrator, coverHash)
        (self.tracks, self.embeddedChapters, self.listening) = (tracks, embeddedChapters, listening)
        chapters =
            embeddedChapters.isEmpty
            ? tracks.enumerated().map { ChapterStart(title: fileTitle($1.path), place: TrackPosition(track: $0, offsetMs: 0)) }
            : embeddedChapters
        chapterStarts = chapters.map(\.place)
    }

    public var durationsMs: [Int64?] { tracks.map(\.durationMs) }
    public var lengthMs: Int64? { bookEnd(durationsMs) }

    /// Nil before the first chapter.
    public func chapterIndex(at place: TrackPosition) -> Int? { chapterStarts.lastIndex { $0 <= place } }
}

extension TrackPosition {
    /// The same place after the list of files has changed. Nil when its file is not in `to`.
    public func moved(from: [Track], to: [Track]) -> TrackPosition? {
        to.firstIndex { $0.id == from[track].id }.map { TrackPosition(track: $0, offsetMs: offsetMs) }
    }
}

extension Listening {
    public func moved(from: [Track], to: [Track]) -> Listening? {
        guard let place = place.moved(from: from, to: to), let furthest = furthest.moved(from: from, to: to) else { return nil }
        var moved = self
        (moved.place, moved.furthest, moved.interruption) = (place, furthest, interruption?.moved(from: from, to: to))
        return moved
    }
}

extension HistoryEntry {
    public func moved(from: [Track], to: [Track]) -> HistoryEntry? {
        guard let place = place.moved(from: from, to: to), let furthest = furthest.moved(from: from, to: to) else { return nil }
        return HistoryEntry(cycle: cycle, place: place, furthest: furthest, atMs: atMs)
    }
}

/// Shared by both devices.
public struct PlaybackSettings: Equatable, Sendable {
    public var skipBackMs: Int64 = 15_000
    public var skipForwardMs: Int64 = 15_000
    public var defaultRatePercent = 100
    public var rewind = RewindRule()

    public init() {}
}

public struct FileInfo: Sendable {
    public let tags: Tags
    public let chapters: [FileChapter]
    /// Nil for an MP3, whose length comes from its frame index.
    public let durationMs: Int64?

    public init(tags: Tags = Tags(), chapters: [FileChapter] = [], durationMs: Int64? = nil) {
        self.tags = tags
        self.chapters = chapters
        self.durationMs = durationMs
    }
}

/// Reads what a file says about itself.
public protocol TagReader: Sendable {
    /// Nil when the file cannot be read as audio.
    func read(_ url: URL) async -> FileInfo?
    /// Also for an MP3 that the frame index does not understand.
    func durationMs(_ url: URL) async -> Int64?
    func cover(_ url: URL) async -> Data?
}

extension Date {
    /// Milliseconds since 1970, as both devices keep them.
    public var ms: Int64 { Int64((timeIntervalSince1970 * 1000).rounded()) }
}
