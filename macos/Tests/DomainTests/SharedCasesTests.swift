import Domain
import Foundation
import Testing

private func cases<T: Decodable>(_ file: String) throws -> [T] {
    let url = URL(filePath: #filePath).appending(path: "../../../../shared-cases/\(file).json").standardized
    let cases = try JSONDecoder().decode([T].self, from: Data(contentsOf: url))
    #expect(!cases.isEmpty)
    return cases
}

@Test func rewind() throws {
    struct Case: Decodable {
        let name: String
        let position, pause, boundary, expected: Int64
        let interruption, expectedInterruption: Int64?
        let rule: RewindRule?
    }
    for c: Case in try cases("rewind") {
        let result = resumeAfterPause(
            positionMs: c.position, interruptionMs: c.interruption, pauseMs: c.pause, boundaryMs: c.boundary, rule: c.rule ?? RewindRule())
        #expect(result.positionMs == c.expected && result.interruptionMs == c.expectedInterruption, "\(c.name)")
    }
}

@Test func positionInTheBook() throws {
    struct Case: Decodable {
        let name: String
        let durations: [Int64?]
        let track: Int
        let offset: Int64
        let global: Int64?
    }
    for c: Case in try cases("global-position") {
        let position = TrackPosition(track: c.track, offsetMs: c.offset)
        #expect(globalPosition(c.durations, position) == c.global, "\(c.name)")
        if let global = c.global { #expect(trackPosition(c.durations, global) == position, "\(c.name)") }
    }
}

@Test func resumingInTheBook() throws {
    struct Case: Decodable {
        let name: String
        let durations: [Int64?]
        let track: Int
        let offset, pause: Int64
        let interruption, expected, expectedInterruption: Int64?
        let chapters: [Int64]?
    }
    for c: Case in try cases("resume-in-book") {
        let result = resumeInBook(
            c.durations, at: TrackPosition(track: c.track, offsetMs: c.offset), interruptionMs: c.interruption, pauseMs: c.pause,
            chapterStartsMs: c.chapters ?? [])
        #expect(result?.positionMs == c.expected && result?.interruptionMs == c.expectedInterruption, "\(c.name)")
    }
}

@Test func chapters() throws {
    struct Case: Decodable {
        let name: String
        let chapters: [Int64]
        let global: Int64
        let expected: Int?
    }
    for c: Case in try cases("chapters") { #expect(chapterAt(c.chapters, c.global) == c.expected, "\(c.name)") }
}

@Test func stepsBetweenChapters() throws {
    struct Case: Decodable {
        let name: String
        let durations: [Int64?]
        let chapters: [TrackPosition]
        let place, previous: TrackPosition
        let next: TrackPosition?
    }
    for c: Case in try cases("chapter-steps") {
        #expect(previousChapter(c.chapters, c.place, c.durations) == c.previous, "\(c.name)")
        #expect(nextChapter(c.chapters, c.place) == c.next, "\(c.name)")
    }
}

@Test func skips() throws {
    struct Case: Decodable {
        let name: String
        let durations: [Int64?]
        let track: Int
        let offset, delta: Int64
        let expected: TrackPosition?
    }
    for c: Case in try cases("skip") {
        #expect(skipTarget(c.durations, from: TrackPosition(track: c.track, offsetMs: c.offset), byMs: c.delta) == c.expected, "\(c.name)")
    }
}

/// The seek points in these cases are for the extractor on Android. AVFoundation seeks by itself.
@Test func mp3Index() throws {
    struct Case: Decodable {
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

        struct Expected: Decodable, Equatable {
            let sampleRate, frames: Int
            let durationMs: Int64
            let declaredFrames: Int?
            let segments: [[Int]]
        }

        let name: String
        let data: [Bytes]
        let expected: Expected?
    }
    for c: Case in try cases("mp3-index") {
        let data = c.data.reduce(into: Data()) { $0.append($1.data) }
        let window = ByteWindow(count: data.count) { data.subdata(in: $0..<$0 + $1) }
        let found = indexMp3(window).map {
            Case.Expected(
                sampleRate: $0.sampleRate, frames: $0.frames, durationMs: $0.durationMs, declaredFrames: $0.declaredFrames,
                segments: $0.runs.map { [$0.frame, $0.offset] })
        }
        #expect(window.error == nil && found == c.expected, "\(c.name)")
    }
}

@Test func revisions() throws {
    struct Case: Decodable {
        let name, order: String
        let a, b, joined: Revision
    }
    for c: Case in try cases("revisions") {
        #expect(c.a.compared(to: c.b).rawValue == c.order, "\(c.name)")
        #expect(c.a.joined(with: c.b) == c.joined, "\(c.name)")
    }
}

@Test func identityOfCopiesAndEditions() throws {
    struct Case: Decodable {
        let name: String
        let hashes: [String?]
        let uid, fingerprint: String?
    }
    for c: Case in try cases("copies") {
        #expect(copyFingerprint(c.hashes) == c.fingerprint, "\(c.name)")
        #expect(editionUid(c.hashes) == c.uid, "\(c.name)")
    }
}

@Test func progress() throws {
    /// One of the fields is set.
    struct Step: Decodable {
        let listen, jump, resume: TrackPosition?
    }
    struct Case: Decodable {
        let name: String
        let durations: [Int64?]
        let furthest, start, expected: TrackPosition
        let steps: [Step]
        let needsConfirmation: Bool
    }
    for c: Case in try cases("progress") {
        var place = c.start
        var progress = Progress.restored(furthest: c.furthest, place: c.start, durationsMs: c.durations)
        for step in c.steps {
            place = step.listen ?? step.jump ?? step.resume ?? place
            if step.listen != nil {
                progress.listen(to: place, c.durations)
            } else if step.jump != nil {
                progress.jump(to: place, c.durations)
            } else if step.resume != nil {
                progress.resume(at: place)
            } else {
                progress.accept(place)
            }
        }
        #expect(progress.furthest == c.expected && progress.needsConfirmation == c.needsConfirmation, "\(c.name)")
    }
}

@Test func bookOperations() throws {
    enum Operation: String, Decodable { case move, rate, startCycle, finish, unfinish, adopt, set, keep, undo, propose }
    struct Record: Decodable {
        let pausedAtMs: Int64
        let place, furthest, interruption: TrackPosition?
        let cycle: String?
        let finishedAtMs, spent: Int64?
        let revision, rateRevision: Revision?
        let ratePercent: Int?

        var listening: Listening {
            var listening = Listening(pausedAtMs: pausedAtMs)
            listening.place = place ?? .start
            listening.furthest = furthest ?? listening.place
            listening.interruption = interruption
            listening.cycle = cycle ?? firstCycle
            listening.finishedAtMs = finishedAtMs
            listening.revision = revision ?? Revision()
            listening.spent = spent ?? 0
            listening.ratePercent = ratePercent ?? 100
            listening.rateRevision = rateRevision ?? Revision()
            return listening
        }
    }
    struct PastCase: Decodable {
        let furthest: TrackPosition
        let finishedAtMs: Int64?

        var cycle: PastCycle { PastCycle(furthest: furthest, finishedAtMs: finishedAtMs) }
    }
    struct Case: Decodable {
        let name, by: String
        let operation: Operation
        let nowMs: Int64
        let record, expected: Record
        let place, furthest: TrackPosition?
        let ratePercent: Int?
        let cycle: String?
        let state: StateCase?
        let joint: Bool?
        let entry: EntryCase?
        let finishedAtMs: Int64?
        let cycleFurthest: TrackPosition?
        /// What is known here about the cycle of `state`.
        let past: PastCase?
        let winner: Side?
        let proposed: StateCase?
        let remembered: [EntryCase]?
    }
    for c: Case in try cases("book-operations") {
        var listening = c.record.listening
        let state = c.state?.state ?? BookState()
        let remembered: [HistoryEntry] =
            switch c.operation {
            case .adopt: c.joint == true ? listening.losing(to: state, nowMs: c.nowMs) : []
            case .set: listening.losing(to: state, nowMs: c.nowMs)
            case .undo: [listening.history(nowMs: c.nowMs)]
            default: []
            }
        #expect(remembered == (c.remembered ?? []).map(\.entry), "\(c.name)")
        switch c.operation {
        case .adopt: listening.adopt(state, past: c.past?.cycle, by: c.by, nowMs: c.nowMs)
        case .set: listening.set(state, past: c.past?.cycle, by: c.by, nowMs: c.nowMs)
        case .keep: listening.keepPlace(after: state, by: c.by)
        case .undo: listening.undo(try #require(c.entry).entry, finishedAtMs: c.finishedAtMs, cycleFurthest: c.cycleFurthest, by: c.by, nowMs: c.nowMs)
        case .propose:
            let book = SyncedBook(uid: "", copy: nil, hashes: [], durationsMs: [], hasCopy: true, listening: listening)
            let found = listening.propose(try #require(c.winner), phone: state, mac: book.state(nowMs: c.nowMs), by: c.by).state
            let expected = try #require(c.proposed).state
            #expect(found.cycle == expected.cycle && found.revision == expected.revision && found.place == expected.place, "\(c.name)")
            #expect(found.furthest == expected.furthest && found.finishedAtMs == expected.finishedAtMs, "\(c.name)")
        case .move: listening.move(to: try #require(c.place), furthest: try #require(c.furthest), interruption: nil, pausedAtMs: c.nowMs, by: c.by)
        case .rate: listening.setRate(try #require(c.ratePercent), by: c.by)
        case .startCycle: listening.startCycle(try #require(c.cycle), by: c.by, nowMs: c.nowMs)
        case .finish: listening.finish(by: c.by, nowMs: c.nowMs)
        case .unfinish: listening.unfinish(by: c.by)
        }
        #expect(listening == c.expected.listening, "\(c.name)")
    }
}

private struct EntryCase: Decodable {
    let cycle: String
    let place, furthest: TrackPosition
    let atMs: Int64

    var entry: HistoryEntry { HistoryEntry(cycle: cycle, place: place, furthest: furthest, atMs: atMs) }
}

/// The cases leave out what has no meaning for them.
private struct StateCase: Decodable {
    let cycle: String?
    let revision, rateRevision: Revision?
    let place, furthest, interruption: TrackPosition?
    let pausedMs, finishedAtMs: Int64?
    let ratePercent: Int?
    let playing: Bool?

    var state: BookState {
        var state = BookState()
        state.cycle = cycle ?? firstCycle
        (state.revision, state.rateRevision) = (revision ?? Revision(), rateRevision ?? Revision())
        (state.place, state.furthest, state.interruption) = (place ?? .start, furthest ?? .start, interruption)
        (state.pausedMs, state.finishedAtMs) = (pausedMs ?? 0, finishedAtMs)
        (state.ratePercent, state.playing) = (ratePercent ?? 100, playing ?? false)
        return state
    }
}

@Test func conflicts() throws {
    struct Case: Decodable {
        let name, expected: String
        let mac, phone: StateCase
    }
    for c: Case in try cases("conflicts") { #expect(judge(mac: c.mac.state, phone: c.phone.state).rawValue == c.expected, "\(c.name)") }
}

@Test func syncRefusals() throws {
    struct Case: Decodable {
        let name, copy, grant: String
        let question, playing, basisIsCurrent: Bool
        let refusal: SyncRefusal?
    }
    for c: Case in try cases("sync-set") {
        let copy: CopyMatch = c.copy == "same" ? .same : c.copy == "NO_COPY" ? .noCopy : c.copy == "CHECKING" ? .checking : .copyDiffers
        let found = syncRefusal(
            copy: copy, question: c.question, playing: c.playing, grant: try #require(GrantCheck(rawValue: c.grant)), basisIsCurrent: c.basisIsCurrent)
        #expect(found == c.refusal, "\(c.name)")
    }
}

@Test func sharedRecords() throws {
    struct Case: Decodable {
        let name, by, expected: String
        let mine: Revision?
        let theirs, revision: Revision
        let mineDeleted, theirsDeleted: Bool?
    }
    for c: Case in try cases("records") {
        let found = settleRecord(
            c.mine, c.theirs, side: try #require(Side(rawValue: c.by)), me: c.by, mineDeleted: c.mineDeleted ?? false,
            theirsDeleted: c.theirsDeleted ?? false)
        #expect(found.change.rawValue == c.expected && found.revision == c.revision, "\(c.name)")
    }
}

@Test func orderOfFiles() throws {
    struct Case: Decodable {
        let name, mine, theirs, by, expected: String
        let mineRevision, theirsRevision, revision: Revision
    }
    for c: Case in try cases("track-order") {
        let found = settleOrder(
            c.mine.map(String.init), c.mineRevision, c.theirs.map(String.init), c.theirsRevision, side: try #require(Side(rawValue: c.by)), me: c.by)
        #expect((found?.change == .take ? c.theirs : c.mine) == c.expected && (found?.revision ?? c.mineRevision) == c.revision, "\(c.name)")
    }
}

@Test func removals() throws {
    struct Case: Decodable {
        let name: String
        let hasCopy, removes: Bool
        let revision, removal: Revision
    }
    for c: Case in try cases("removals") { #expect(Domain.removes(c.removal, listening: c.revision, hasCopy: c.hasCopy) == c.removes, "\(c.name)") }
}

@Test func naturalOrder() throws {
    struct Case: Decodable {
        let name: String
        let sorted: [String]
    }
    for c: Case in try cases("natural-order") { #expect(c.sorted.reversed().sortedNaturally { $0 } == c.sorted, "\(c.name)") }
}

private struct File: Decodable {
    let path: String
    let tags: Tags?
    let chapters: [FileChapter]?
}

@Test func grouping() throws {
    struct Case: Decodable {
        let name: String
        let files: [File]
        let rules: [String: SplitRule]?
        let wholeSource: Bool?
        let books: [FoundBook]
        let undecided: [UndecidedFiles]
    }
    for c: Case in try cases("grouping") {
        let files = c.files.reversed().map { ScannedFile(path: $0.path, tags: $0.tags ?? Tags()) }
        let found = groupFiles(files, rules: c.rules ?? [:], wholeSource: c.wholeSource ?? false)
        #expect(found.books == c.books && found.undecided == c.undecided, "\(c.name)")
        #expect(undecidedFolders(c.undecided.flatMap(\.files)) == c.undecided, "\(c.name)")
    }
}

@Test func metadata() throws {
    struct Case: Decodable {
        let name, book: String
        let files: [File]
        let expected: BookDescription
    }
    for c: Case in try cases("metadata") { #expect(describeBook(c.book, c.files.map { $0.tags ?? Tags() }) == c.expected, "\(c.name)") }
}

@Test func chaptersOfFiles() throws {
    struct Case: Decodable {
        let name: String
        let files: [File]
        let expected: [ChapterStart]
    }
    for c: Case in try cases("file-chapters") {
        let files = c.files.map { ChapterSource(path: $0.path, tags: $0.tags ?? Tags(), chapters: $0.chapters ?? []) }
        #expect(chaptersOf(files) { "Rozdział \($0)" } == c.expected, "\(c.name)")
    }
}
