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
            interruptionMs: c.interruption, pauseMs: c.pause)
        let expected = c.expected.map { RewindResult(positionMs: $0, interruptionMs: c.expectedInterruption) }
        #expect(result == expected, "\(c.name)")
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
