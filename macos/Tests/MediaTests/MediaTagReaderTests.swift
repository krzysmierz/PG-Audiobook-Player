import AVFoundation
import Domain
import Foundation
import Testing
@testable import Media

private func bytes(_ value: Int) -> Data { Data([UInt8(value >> 24 & 255), UInt8(value >> 16 & 255), UInt8(value >> 8 & 255), UInt8(value & 255)]) }
private func frame(_ id: String, _ body: Data) -> Data { Data(id.utf8) + bytes(body.count) + [0, 0] + body }
private func text(_ id: String, _ text: String) -> Data { frame(id, Data([1, 0xFF, 0xFE]) + text.data(using: .utf16LittleEndian)!) }

private func chapter(_ id: String, _ start: Int, _ end: Int, _ title: String) -> Data {
    frame("CHAP", Data(id.utf8) + [0] + bytes(start) + bytes(end) + bytes(0xFFFF_FFFF) + bytes(0xFFFF_FFFF) + text("TIT2", title))
}

/// 10 s of silence after the tag.
private func mp3(_ tag: Data) -> Data {
    let size = tag.count
    let header = Data("ID3".utf8) + [3, 0, 0, UInt8(size >> 21 & 127), UInt8(size >> 14 & 127), UInt8(size >> 7 & 127), UInt8(size & 127)]
    return (0..<383).reduce(into: header + tag) { data, _ in data.append(Data([0xFF, 0xFB, 0x90, 0]) + Data(count: 413)) }
}

struct MediaTagReaderTests {
    private let reader = MediaTagReader()

    @Test func readsTheTagsAndChaptersOfAnMp3() async throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let file = folder.appending(path: "a.mp3")
        var tag = text("TIT2", "Część 1") + text("TALB", "Żółta książka") + text("TPE1", "Artysta") + text("TPE2", "Autorka")
        tag += text("TCOM", "Kompozytor") + text("TRCK", "3/12") + text("TPOS", "1/2") + text("TLAN", "pol") + text("TYER", "2019")
        tag += frame("TXXX", Data([0]) + Data("Narrator".utf8) + [0] + Data("Jan Nowak".utf8))
        tag += frame("CTOC", Data("toc".utf8) + [0, 3, 2] + Data("c1".utf8) + [0] + Data("c2".utf8) + [0])
        try mp3(tag + chapter("c1", 0, 4_000, "Wstęp") + chapter("c2", 4_000, 10_000, "Dalej")).write(to: file)
        let info = try #require(await reader.read(file))
        let expected = Tags(
            title: "Część 1", album: "Żółta książka", author: "Autorka", narrator: "Jan Nowak", year: 2019, language: "pol", disc: 1, track: 3)
        #expect(info.tags == expected)
        #expect(info.chapters == [FileChapter(title: "Wstęp", startMs: 0), FileChapter(title: "Dalej", startMs: 4_000)])
        // The frame index gives it later.
        #expect(info.durationMs == nil)
        #expect(await reader.durationMs(file) != nil)
    }

    @Test func readsTheLengthOfOtherFilesAndNothingFromADamagedOne() async throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let (good, bad) = (folder.appending(path: "a.wav"), folder.appending(path: "b.m4b"))
        try writeSilence(good, seconds: 2)
        try Data("to nie jest dźwięk".utf8).write(to: bad)
        #expect(await reader.read(good)?.durationMs == 2_000)
        #expect(await reader.read(bad) == nil)
        #expect(await reader.cover(bad) == nil)
    }

    @Test func readsTheTagsOfAnM4b() async throws {
        let folder = try temporaryFolder()
        defer { try? FileManager.default.removeItem(at: folder) }
        let (source, file) = (folder.appending(path: "a.wav"), folder.appending(path: "a.m4a"))
        try writeSilence(source, seconds: 2)
        func item(_ identifier: AVMetadataIdentifier, _ value: any NSCopying & NSObjectProtocol, _ type: String? = nil) -> AVMetadataItem {
            let item = AVMutableMetadataItem()
            item.identifier = identifier
            item.value = value
            item.dataType = type
            return item
        }
        let export = try #require(AVAssetExportSession(asset: AVURLAsset(url: source), presetName: AVAssetExportPresetAppleM4A))
        export.outputURL = file
        export.outputFileType = .m4a
        export.metadata = [
            item(.iTunesMetadataSongName, "Solaris" as NSString), item(.iTunesMetadataAlbumArtist, "Stanisław Lem" as NSString),
            item(.iTunesMetadataComposer, "Jan Nowak" as NSString), item(.iTunesMetadataReleaseDate, "2005-03-01" as NSString),
            item(.iTunesMetadataTrackNumber, Data([0, 0, 0, 7, 0, 9, 0, 0]) as NSData, kCMMetadataBaseDataType_RawData as String),
        ]
        await export.export()
        try #require(export.status == .completed)
        let info = try #require(await reader.read(file))
        #expect(info.tags == Tags(title: "Solaris", author: "Stanisław Lem", narrator: "Jan Nowak", year: 2005, track: 7))
        #expect(abs((info.durationMs ?? 0) - 2_000) < 100)
    }

    /// Needs the files made by poc/make-samples.sh.
    @Test(.enabled(if: samples != nil)) func readsTheChaptersOfAnM4b() async throws {
        let file = try #require(samples).appending(path: "1 rozdziały.m4b")
        let info = try #require(await reader.read(file))
        #expect(info.durationMs == 300_000)
        #expect(info.chapters.map(\.startMs) == [0, 100_000, 200_000])
        #expect(info.chapters.map(\.title) == ["Rozdział 1", "Rozdział 2", "Rozdział 3"])
    }
}

private let samples = ProcessInfo.processInfo.environment["POC_SAMPLES"].map { URL(filePath: $0) }
