import Foundation
import Testing
@testable import Domain

private struct RevisionCase: Decodable {
    let name, order: String
    let a, b, joined: Revision
}

private struct CopyCase: Decodable {
    let name: String
    let hashes: [String?]
    let expected: String?
}

private struct FurthestCase: Decodable {
    let name: String
    let durations: [Int64?]
    let furthest, anchor, position, expected: TrackPosition
}

private struct ConflictCase: Decodable {
    struct Device: Decodable {
        let cycle: String
        let place, furthest: TrackPosition
        let playing: Bool

        var state: BookState {
            var state = BookState()
            (state.cycle, state.place, state.furthest, state.playing) = (cycle, place, furthest, playing)
            return state
        }
    }

    let name, expected: String
    let mac, phone: Device
}

private struct SyncSetCase: Decodable {
    let name, copy, grant: String
    let recognizing: Bool?
    let question, playing, basisIsCurrent: Bool
    let refusal: String?
}

private struct OperationCase: Decodable {
    let name, operation, by: String
    let record, expected: BookRecord
    let place, furthest: TrackPosition?
    let state: BookState?
    let joint: Bool?
    let draft: BookRecord?
    let hasChosenPlace, hasChosenRate: Bool?
    let nowMs: Int64
    let durations: [Int64?]
}

@Test func revisionsMatchSharedCases() throws {
    let cases: [RevisionCase] = try load("revisions.json")
    #expect(!cases.isEmpty)
    for c in cases {
        #expect(c.a.compared(to: c.b).rawValue == c.order, "\(c.name)")
        #expect(c.a.joined(with: c.b) == c.joined, "\(c.name)")
    }
}

@Test func copiesMatchSharedCases() throws {
    let cases: [CopyCase] = try load("copies.json")
    #expect(!cases.isEmpty)
    for c in cases { #expect(copyFingerprint(c.hashes) == c.expected, "\(c.name)") }
}

@Test func furthestProgressMatchesSharedCases() throws {
    let cases: [FurthestCase] = try load("furthest.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let found = furthestProgress(c.furthest, anchor: c.anchor, position: c.position, durationsMs: c.durations)
        #expect(found == c.expected, "\(c.name)")
    }
}

@Test func conflictsMatchSharedCases() throws {
    let cases: [ConflictCase] = try load("conflicts.json")
    #expect(!cases.isEmpty)
    for c in cases { #expect(judge(mac: c.mac.state, phone: c.phone.state).rawValue == c.expected, "\(c.name)") }
}

@Test func syncRefusalMatchesSharedCases() throws {
    let cases: [SyncSetCase] = try load("sync-set.json")
    #expect(!cases.isEmpty)
    for c in cases {
        let refusal = syncRefusal(
            recognizing: c.recognizing ?? false, copy: try #require(CopyMatch(rawValue: c.copy)), question: c.question,
            playing: c.playing,
            grant: try #require(GrantCheck(rawValue: c.grant)), basisIsCurrent: c.basisIsCurrent)
        #expect(refusal?.rawValue == c.refusal, "\(c.name)")
    }
}

@Test func bookOperationsMatchSharedCases() throws {
    let cases: [OperationCase] = try load("book-operations.json")
    #expect(!cases.isEmpty)
    for c in cases {
        var record = c.record
        switch c.operation {
        case "move":
            record.move(
                to: try #require(c.place), furthest: try #require(c.furthest), interruption: nil, pausedAtMs: c.nowMs, by: c.by)
        case "adopt":
            record.adopt(
                try #require(c.state), joint: c.joint ?? false, by: c.by, nowMs: c.nowMs, durationsMs: c.durations)
        case "set": record.set(try #require(c.state), by: c.by, nowMs: c.nowMs)
        case "transfer":
            record.transfer(try #require(c.state), by: c.by, nowMs: c.nowMs, durationsMs: c.durations)
        case "keep": record.keepPlace(after: try #require(c.state), by: c.by)
        case "undo": record.undo(by: c.by, nowMs: c.nowMs)
        case "reopen":
            record.reopen(
                try #require(c.draft), hasChosenPlace: try #require(c.hasChosenPlace as Bool?),
                hasChosenRate: try #require(c.hasChosenRate as Bool?), by: c.by, nowMs: c.nowMs, durationsMs: c.durations)
        default: Issue.record("\(c.operation)")
        }
        #expect(record == c.expected, "\(c.name)")
    }
}
