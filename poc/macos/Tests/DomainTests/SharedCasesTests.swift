import Foundation
import Testing
@testable import Domain

struct RewindCase: Decodable {
    let name: String
    let position, pause, boundary, expected: Int64
    let interruption, expectedInterruption: Int64?
}

struct GlobalCase: Decodable {
    let name: String
    let durations: [Int64?]
    let track: Int
    let offset: Int64
    let global: Int64?
}

struct ResumeCase: Decodable {
    let name: String
    let durations: [Int64?]
    let track: Int
    let offset, pause: Int64
    let interruption, expected, expectedInterruption: Int64?
    let chapters: [Int64]?
}

struct ChapterCase: Decodable {
    let name: String
    let chapters: [Int64]
    let global: Int64
    let expected: Int?
}

struct Mp3Case: Decodable {
    /// `hex` padded with zeros to `size` bytes and repeated.
    struct Bytes: Decodable {
        let hex: String
        let size, `repeat`: Int

        var data: Data {
            let digits = Array(hex)
            var part = Data(stride(from: 0, to: digits.count, by: 2).map { UInt8(String(digits[$0...$0 + 1]), radix: 16)! })
            part.append(Data(count: size - part.count))
            return (0..<`repeat`).reduce(into: Data()) { data, _ in data.append(part) }
        }
    }

    struct Seek: Decodable, Equatable {
        let timeMs: Int64
        let frame, offset: Int
    }

    struct Expected: Decodable, Equatable {
        let sampleRate, frames: Int
        let durationMs: Int64
        let declaredFrames: Int?
        let segments: [[Int]]
        let seeks: [Seek]
    }

    let name: String
    let data: [Bytes]
    let expected: Expected?
}

struct SkipCase: Decodable {
    let name: String
    let durations: [Int64?]
    let track: Int
    let offset, delta: Int64
    let expected: Int64?
}

func load<T: Decodable>(_ file: String) throws -> T {
    let url = URL(filePath: #filePath).appending(path: "../../../../shared-cases/\(file)").standardized
    return try JSONDecoder().decode(T.self, from: Data(contentsOf: url))
}

@Test func rewindMatchesSharedCases() throws {
    let cases: [RewindCase] = try load("rewind.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let result = resumeAfterPause(
            positionMs: c.position, interruptionMs: c.interruption, pauseMs: c.pause, boundaryMs: c.boundary)
        #expect(result == RewindResult(positionMs: c.expected, interruptionMs: c.expectedInterruption), "\(c.name)")
    }
}

@Test func globalPositionMatchesSharedCases() throws {
    let cases: [GlobalCase] = try load("global-position.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let position = TrackPosition(track: c.track, offsetMs: c.offset)
        #expect(globalPosition(durationsMs: c.durations, at: position) == c.global, "\(c.name)")
        if let global = c.global {
            #expect(trackPosition(durationsMs: c.durations, globalMs: global) == position, "\(c.name)")
        }
    }
}

@Test func resumeInBookMatchesSharedCases() throws {
    let cases: [ResumeCase] = try load("resume-in-book.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let result = resumeInBook(
            durationsMs: c.durations, position: TrackPosition(track: c.track, offsetMs: c.offset),
            interruptionMs: c.interruption, pauseMs: c.pause, chapterStartsMs: c.chapters ?? [])
        let expected = c.expected.map { RewindResult(positionMs: $0, interruptionMs: c.expectedInterruption) }
        #expect(result == expected, "\(c.name)")
    }
}

@Test func chapterMatchesSharedCases() throws {
    let cases: [ChapterCase] = try load("chapters.json")
    #expect(!cases.isEmpty)
    for c in cases { #expect(chapterAt(chapterStartsMs: c.chapters, globalMs: c.global) == c.expected, "\(c.name)") }
}

@Test func mp3IndexMatchesSharedCases() throws {
    let cases: [Mp3Case] = try load("mp3-index.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let index = indexMp3(c.data.reduce(into: Data()) { $0.append($1.data) })
        let found = index.map { index in
            Mp3Case.Expected(
                sampleRate: index.sampleRate, frames: index.frames, durationMs: index.durationMs,
                declaredFrames: index.declaredFrames, segments: index.runs.map { [$0.frame, $0.offset] },
                seeks: (c.expected?.seeks ?? []).map {
                    let point = index.seekPoint(timeUs: $0.timeMs * 1000)
                    return Mp3Case.Seek(timeMs: $0.timeMs, frame: point.frame, offset: point.offset)
                })
        }
        #expect(found == c.expected, "\(c.name)")
    }
}

@Test func skipMatchesSharedCases() throws {
    let cases: [SkipCase] = try load("skip.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let position = TrackPosition(track: c.track, offsetMs: c.offset)
        #expect(skipTarget(durationsMs: c.durations, from: position, byMs: c.delta) == c.expected, "\(c.name)")
    }
}
