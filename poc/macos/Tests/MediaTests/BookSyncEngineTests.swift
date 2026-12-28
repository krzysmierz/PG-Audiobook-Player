import Domain
import Foundation
import Testing
@testable import Media

/// The real player as the source and the target of synchronized places.
@MainActor private func opened(_ dir: URL, _ files: [URL]) async throws -> PlayerEngine {
    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(files)
    try await recognized(engine)
    return engine
}

@MainActor private func recognized(_ engine: PlayerEngine) async throws {
    #expect(await happens { engine.openBook != nil })
}

private func state(_ place: TrackPosition, _ revision: Revision, cycle: String = firstCycle) -> BookState {
    var state = BookState()
    (state.place, state.furthest, state.revision, state.cycle) = (place, place, revision, cycle)
    return state
}

@MainActor @Test func adoptedPlaceMovesThePlayerWithoutSoundAndSurvivesARestart() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let engine = try await opened(dir, try makeBook(in: dir))
    let book = try #require(engine.openBook)
    let target = TrackPosition(track: 2, offsetMs: 1_500)
    #expect(engine.commit { $0.books[book]?.adopt(state(target, Revision(["phone": 1])), by: "mac", nowMs: 0, durationsMs: []) })
    #expect(engine.position == target)
    #expect(!engine.isPlaying)

    let second = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await second.restore()
    try await recognized(second)
    #expect(second.position == target)
    #expect(second.library.installation == engine.library.installation)
    #expect(second.openRecord?.revision == Revision(["phone": 1]))
    await second.play()
    #expect(await happens { second.position.offsetMs > 1_500 })
    second.pause()
    #expect(second.position.track == 2)
    #expect(second.openRecord?.revision[second.library.installation] ?? 0 > 0)
}

@MainActor @Test func refusedSaveMovesNothing() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let engine = try await opened(dir, try makeBook(in: dir))
    let book = try #require(engine.openBook)
    await engine.seek(toGlobal: 1_000)
    let before = (engine.position, engine.library)
    try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: dir.path)
    defer { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path) }
    let place = TrackPosition(track: 1, offsetMs: 0)
    #expect(!engine.commit { $0.books[book]?.set(state(place, Revision(["phone": 1])), by: "mac", nowMs: 0) })
    #expect(engine.position == before.0)
    #expect(engine.library == before.1)
}

@MainActor @Test func reopenedBookReturnsToItsPlaceAndAnotherBookKeepsItsOwn() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    let engine = try await opened(dir, files)
    await engine.seek(toGlobal: 5_500)
    await engine.open([files[0]])
    try await recognized(engine)
    #expect(engine.globalMs == 0)
    await engine.open(files)
    try await recognized(engine)
    #expect(engine.position == TrackPosition(track: 2, offsetMs: 500))
}

@MainActor @Test(arguments: [false, true])
func onlyASeekReplacesTheSavedPlaceOfAReopenedBook(seeks: Bool) async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir, seconds: [2, 3, 60])
    let engine = try await opened(dir, files)
    await engine.seek(toGlobal: 35_000)
    await engine.open([files[0]])
    try await recognized(engine)
    // Recognition fails on a file that cannot be read and starts again with play.
    try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: files[2].path)
    await engine.open(files)
    try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: files[2].path)
    if seeks { await engine.seek(toGlobal: 1_000) }
    #expect(engine.openBook == nil)
    await engine.play()
    try await recognized(engine)
    engine.pause()
    #expect(engine.position.track == (seeks ? 0 : 2))
    if !seeks { #expect(engine.position.offsetMs >= 30_000) }
}

@MainActor @Test func placeChosenBeforeRecognitionSurvivesARestart() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir, seconds: [2, 3, 90])
    let engine = try await opened(dir, files)
    await engine.seek(toGlobal: 1_000)
    await engine.open([files[0]])
    try await recognized(engine)
    try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: files[2].path)
    await engine.open(files)
    await engine.seek(toGlobal: 70_000)
    try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: files[2].path)
    #expect(engine.openBook == nil)

    let second = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await second.restore()
    try await recognized(second)
    #expect(second.position == TrackPosition(track: 2, offsetMs: 65_000))
    #expect(second.openRecord?.history.last?.place == TrackPosition(track: 0, offsetMs: 1_000))
}

@MainActor @Test func placeSetDuringPlaybackIsAlwaysReached() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let engine = try await opened(dir, try makeBook(in: dir, seconds: [60, 60]))
    let book = try #require(engine.openBook)
    await engine.play()
    for round in 1...40 {
        let target = TrackPosition(track: round % 2, offsetMs: 30_000)
        #expect(engine.commit { $0.books[book]?.set(state(target, Revision(["phone": Int64(round)])), by: "mac", nowMs: 0) })
        try await Task.sleep(for: .milliseconds(37))
        #expect(engine.position.track == target.track)
        #expect((30_000...31_000).contains(engine.position.offsetMs))
    }
    engine.pause()
}

@MainActor @Test func placeOutsideTheOpenedFilesIsIgnored() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    let engine = try await opened(dir, files)
    let book = try #require(engine.openBook)
    await engine.open([files[0]])
    try await recognized(engine)
    #expect(engine.commit {
        $0.books[book] = BookRecord(place: TrackPosition(track: 50, offsetMs: 0), pausedAtMs: 0)
    })
    await engine.open(files)
    try await recognized(engine)
    #expect(engine.openBook == book)
    #expect(engine.position == .start)
}

@MainActor @Test func playingAfterTheEndStartsANewCycleThatCanBeUndone() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let engine = try await opened(dir, try makeBook(in: dir))
    await engine.seek(toGlobal: 9_000)
    await engine.play()
    engine.pause()
    #expect(engine.openRecord?.cycle != firstCycle)
    #expect(engine.position.track == 0)
    engine.undo()
    #expect(engine.openRecord?.cycle == firstCycle)
    #expect(engine.globalMs == 9_000)
}

@MainActor @Test func olderCopyOfTheStateBecomesANewInstallation() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")
    let engine = try await opened(dir, try makeBook(in: dir))
    await engine.seek(toGlobal: 1_000)
    let copy = try Data(contentsOf: stateFile)

    let second = PlayerEngine(stateFile: stateFile, muted: true)
    await second.restore()
    await second.seek(toGlobal: 2_500)
    #expect(second.library.installation == engine.library.installation)

    try copy.write(to: stateFile)
    let restored = PlayerEngine(stateFile: stateFile, muted: true)
    await restored.restore()
    #expect(restored.library.installation != engine.library.installation)
    #expect(restored.globalMs == 1_000)
    await restored.seek(toGlobal: 1_500)
    #expect(restored.openRecord?.revision[restored.library.installation] == 1)
    #expect(restored.openRecord?.revision[engine.library.installation] == engine.openRecord?.revision[engine.library.installation])
}

@MainActor @Test func stateFromBeforeSynchronizationKeepsItsPlace() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")
    try JSONEncoder().encode(SavedState(
        files: try makeBook(in: dir), track: 1, offsetMs: 700, rate: 1.25, interruptionMs: nil, pausedAt: .now)).write(to: stateFile)
    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    await engine.restore()
    try await recognized(engine)
    #expect(engine.position == TrackPosition(track: 1, offsetMs: 700))
    #expect(engine.openRecord?.furthest == engine.position)
    #expect(engine.openRecord?.ratePercent == 125)
    #expect(engine.openRecord?.rateRevision == Revision([engine.library.installation: 1]))
    #expect(engine.openRecord?.revision == Revision([engine.library.installation: 1]))
}

@MainActor @Test func replacedFileIsAnotherCopy() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    let engine = try await opened(dir, files)
    await engine.seek(toGlobal: 2_500)
    let old = try #require(engine.openBook)
    try FileManager.default.removeItem(at: files[2])
    try FileManager.default.copyItem(at: files[0], to: files[2])

    let second = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await second.restore()
    try await recognized(second)
    #expect(second.openBook != old)
    #expect(second.position == TrackPosition(track: 1, offsetMs: 500))
    #expect(second.library.books[old]?.place == TrackPosition(track: 1, offsetMs: 500))
}

/// Opening another book must not wait for the files of the previous one, and must not lose what was done to it.
@MainActor @Test(arguments: [false, true])
func choicesBeforeRecognitionSurviveOpeningAnotherBook(isFileMissing: Bool) async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    let other = try makeBook(in: dir.appending(path: "other"), seconds: [6])
    var engine = try await opened(dir, files)
    await engine.seek(toGlobal: 5_500)
    if isFileMissing {
        // A restored book belongs to its copy also when one of its files is gone for good.
        try FileManager.default.removeItem(at: files[1])
        engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
        await engine.restore()
    } else {
        try FileManager.default.setAttributes([.posixPermissions: 0], ofItemAtPath: files[2].path)
        await engine.open(files)
    }
    await engine.seek(toGlobal: 1_000)
    engine.setRate(1.5)
    #expect(engine.openBook == nil)
    if !isFileMissing { try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: files[2].path) }
    let opening = engine.library.books.keys.first
    await engine.open(other)
    engine.setRate(1)
    try await recognized(engine)
    let left = try #require(opening.flatMap { engine.library.books[$0] })
    #expect(left.place == TrackPosition(track: 0, offsetMs: 1_000))
    #expect(left.ratePercent == 150)
    #expect(engine.position == .start)
    guard !isFileMissing else { return }
    await engine.open(files)
    try await recognized(engine)
    #expect(engine.globalMs == 1_000)
    #expect(engine.rate == 1.5)
}

/// A place must not move to other files, neither the other way round (D-03).
@MainActor @Test func filesReplacedWithAnotherKnownCopyKeepItsOwnPlace() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let a = try makeBook(in: dir.appending(path: "a"), seconds: [90])
    let b = try makeBook(in: dir.appending(path: "b"), seconds: [80])
    let engine = try await opened(dir, b)
    engine.setRate(1.25)
    await engine.seek(toGlobal: 1_000)
    await engine.open(a)
    try await recognized(engine)
    engine.setRate(1.5)
    await engine.play()
    #expect(await happens { engine.position.offsetMs > 300 })
    engine.pause()
    await engine.seek(toGlobal: 70_000)
    try FileManager.default.removeItem(at: a[0])
    try FileManager.default.copyItem(at: b[0], to: a[0])

    let second = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await second.restore()
    try await recognized(second)
    #expect(second.globalMs == 1_000)
    #expect(second.rate == 1.25)
    let furthest = try #require(second.openRecord?.furthest)
    await second.seek(toGlobal: 2_000)
    #expect(second.openRecord?.furthest == furthest)
}

@MainActor @Test func placeInAChangedFileStaysOutOfTheOldCopyWhenAnotherFileIsMissing() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    let other = try makeBook(in: dir.appending(path: "other"), seconds: [8])
    let engine = try await opened(dir, files)
    await engine.seek(toGlobal: 1_000)
    let old = try #require(engine.openBook)
    try FileManager.default.removeItem(at: files[2])
    try FileManager.default.removeItem(at: files[0])
    try FileManager.default.copyItem(at: other[0], to: files[0])

    let second = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await second.restore()
    await second.seek(toGlobal: 6_000)
    await second.open(other)
    try await recognized(second)
    #expect(second.library.books[old]?.place == TrackPosition(track: 0, offsetMs: 1_000))
}
