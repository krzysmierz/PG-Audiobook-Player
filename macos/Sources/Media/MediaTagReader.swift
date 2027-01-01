import AVFoundation
import Domain
import Foundation

/// One strange file must not stop the whole import.
private let longestRead = Duration.seconds(30)

public struct MediaTagReader: TagReader {
    public init() {}

    public func read(_ url: URL) async -> FileInfo? {
        await load(url) { asset in
            let tags = try await tags(asset.load(.metadata))
            let chapters = try await chapters(asset)
            // The length of an MP3 comes later, with its frame index. Its header can describe a longer file.
            return FileInfo(tags: tags, chapters: chapters, durationMs: isMp3(url) ? nil : try await length(asset))
        }
    }

    public func durationMs(_ url: URL) async -> Int64? { await load(url, length) }

    public func cover(_ url: URL) async -> Data? {
        await load(url) { asset in
            let items = try await asset.load(.metadata).filter { $0.commonKey == .commonKeyArtwork }
            return try await items.first?.load(.dataValue)
        }
    }

    /// Nil for a damaged file. The import marks it once it fails to give a length.
    private func load<T>(_ url: URL, _ read: (AVURLAsset) async throws -> T?) async -> T? {
        let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: !isMp3(url)])
        let limit = Task {
            try await Task.sleep(for: longestRead)
            asset.cancelLoading()
        }
        defer { limit.cancel() }
        return try? await read(asset)
    }

    /// The whole asset can be reported shorter than its audio, by 25 ms in an M4A.
    private func length(_ asset: AVURLAsset) async throws -> Int64? {
        try await asset.loadTracks(withMediaType: .audio).first?.load(.timeRange).duration.ms
    }

    /// The names say less than the contents, and an MP3 is often called something else.
    private func isMp3(_ url: URL) -> Bool {
        guard let file = try? FileHandle(forReadingFrom: url) else { return false }
        defer { try? file.close() }
        guard let start = try? file.read(upToCount: 3), start.count == 3 else { return false }
        return start == Data("ID3".utf8) || start[0] == 0xFF && start[1] & 0xE0 == 0xE0
    }

    private func tags(_ items: [AVMetadataItem]) async throws -> Tags {
        func text(_ identifiers: AVMetadataIdentifier...) async throws -> String? {
            for identifier in identifiers {
                for item in items where item.identifier == identifier {
                    if let text = try await item.load(.stringValue)?.trimmed { return text }
                }
            }
            return nil
        }
        func own() async throws -> String? {
            for item in items {
                let name =
                    item.identifier == .id3MetadataUserText
                    ? try await item.load(.extraAttributes)?[.info] as? String : item.identifier?.rawValue.split(separator: ".").last.map(String.init)
                if let name, ["narrator", "lektor"].contains(name.lowercased()), let text = try await item.load(.stringValue)?.trimmed { return text }
            }
            return nil
        }
        /// „3/12” in ID3, and two bytes at an offset of two in MPEG-4.
        func number(_ id3: AVMetadataIdentifier, _ iTunes: AVMetadataIdentifier) async throws -> Int? {
            if let text = try await text(id3) { return text.split(separator: "/").first.flatMap { Int($0.trimmingCharacters(in: .whitespaces)) } }
            guard let data = try await items.first(where: { $0.identifier == iTunes })?.load(.dataValue), data.count >= 4 else { return nil }
            let value = Int(data[data.startIndex + 2]) << 8 | Int(data[data.startIndex + 3])
            return value == 0 ? nil : value
        }
        let day = try await text(.id3MetadataRecordingTime, .id3MetadataYear, .iTunesMetadataReleaseDate)
        let narrator = try await own()
        return Tags(
            title: try await text(.commonIdentifierTitle, .id3MetadataTitleDescription, .iTunesMetadataSongName),
            album: try await text(.commonIdentifierAlbumName, .id3MetadataAlbumTitle, .iTunesMetadataAlbum),
            author: try await text(
                .id3MetadataBand, .iTunesMetadataAlbumArtist, .commonIdentifierArtist, .id3MetadataLeadPerformer, .iTunesMetadataArtist),
            // Audiobooks have no tag of their own for the narrator and use the composer.
            narrator: narrator == nil ? try await text(.id3MetadataComposer, .iTunesMetadataComposer) : narrator,
            year: day.flatMap { Int($0.prefix(4)) }, language: try await text(.id3MetadataLanguage),
            disc: try await number(.id3MetadataPartOfASet, .iTunesMetadataDiscNumber),
            track: try await number(.id3MetadataTrackNumber, .iTunesMetadataTrackNumber))
    }

    private func chapters(_ asset: AVURLAsset) async throws -> [FileChapter] {
        // Asking for a language that the file does not name gives nothing.
        guard let locale = try await asset.load(.availableChapterLocales).first else { return [] }
        var chapters: [FileChapter] = []
        for group in try await asset.loadChapterMetadataGroups(withTitleLocale: locale, containingItemsWithCommonKeys: []) {
            let title = try await group.items.first { $0.commonKey == .commonKeyTitle }?.load(.stringValue)
            if let start = group.timeRange.start.ms { chapters.append(FileChapter(title: title, startMs: max(0, start))) }
        }
        return chapters
    }
}

extension CMTime {
    var ms: Int64? { isNumeric ? Int64((seconds * 1000).rounded()) : nil }
}
