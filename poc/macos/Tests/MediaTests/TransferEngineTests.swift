import Domain
import Foundation
import Testing
@testable import Media

/// The real player as the receiver of a transfer.
@MainActor private func withBook(
    refusal: SyncRefusal? = nil, _ test: (PlayerEngine, String, [URL], URL) async throws -> Void
) async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir, seconds: [2, 3, 20])
    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true) { refusal }
    await engine.open(files)
    #expect(await happens { engine.openBook != nil })
    await engine.seek(toGlobal: 500)
    try await test(engine, #require(engine.openBook), files, dir)
}

private func offer(_ place: TrackPosition, rate: Int = 100) -> BookState {
    var state = BookState()
    (state.place, state.furthest, state.ratePercent) = (place, place, rate)
    (state.revision, state.rateRevision) = (Revision(["phone": 1]), Revision(["phone": 1]))
    return state
}

@MainActor private func readiness(_ engine: PlayerEngine, _ place: TrackPosition) async -> SyncRefusal? {
    await withCheckedContinuation { answer in engine.checkReadiness(at: place) { answer.resume(returning: $0) } }
}

@MainActor private func grows(_ engine: PlayerEngine, _ place: TrackPosition, rate: Int = 100) async {
    await withCheckedContinuation { done in engine.begin(at: place, ratePercent: rate) { done.resume() } }
}

@MainActor @Test func begunPlaceIsSavedOnlyAfterTheSoundAndPlaysOn() async throws {
    try await withBook { engine, book, _, _ in
        var changes: [PlayerChange] = []
        engine.onChange = { changes.append($0) }
        let place = TrackPosition(track: 2, offsetMs: 7_000)
        #expect(await readiness(engine, place) == nil)
        await grows(engine, place, rate: 150)
        #expect(engine.position == TrackPosition(track: 0, offsetMs: 500))
        #expect(engine.openRecord?.place == TrackPosition(track: 0, offsetMs: 500))
        #expect(!engine.isPlaying)
        #expect(changes.isEmpty)
        #expect(engine.keepBegun { $0.books[book]?.transfer(offer(place, rate: 150), by: "mac", nowMs: 0, durationsMs: []) })
        #expect(engine.isPlaying)
        #expect(engine.rate == 1.5)
        #expect(engine.openRecord?.place == place)
        #expect(engine.position.track == 2 && (7_000..<8_000).contains(engine.position.offsetMs))
        #expect(changes == [.started])
        #expect(await happens { engine.position.offsetMs > 7_600 })
        engine.pause()
        #expect(engine.openRecord?.furthest == engine.position)
    }
}

@MainActor @Test func abandonedStartReturnsToTheOwnPlace() async throws {
    try await withBook { engine, _, _, _ in
        let before = engine.library
        let place = TrackPosition(track: 2, offsetMs: 7_000)
        await grows(engine, place, rate: 150)
        engine.stopBegun()
        #expect(!engine.isPlaying)
        #expect(engine.library == before)
        #expect(engine.rate == 1)
        await engine.play()
        #expect(await happens { engine.position.offsetMs > 600 })
        engine.pause()
        #expect(engine.position.track == 0)
        #expect(engine.position.offsetMs < 1_900)
    }
}

@MainActor @Test func checkedButUnusedPlaceDoesNotMoveTheBook() async throws {
    try await withBook { engine, _, _, _ in
        #expect(await readiness(engine, TrackPosition(track: 2, offsetMs: 7_000)) == nil)
        try await Task.sleep(for: .milliseconds(300)) // The queue moves after the answer.
        await engine.play()
        #expect(await happens { engine.position.offsetMs > 600 })
        engine.pause()
        #expect(engine.position.track == 0)
    }
}

@MainActor @Test func startThatCannotBeSavedKeepsTheOwnPlace() async throws {
    try await withBook { engine, book, _, dir in
        let before = engine.library
        let place = TrackPosition(track: 2, offsetMs: 7_000)
        await grows(engine, place)
        try FileManager.default.setAttributes([.posixPermissions: 0o500], ofItemAtPath: dir.path)
        defer { try? FileManager.default.setAttributes([.posixPermissions: 0o700], ofItemAtPath: dir.path) }
        #expect(!engine.keepBegun { $0.books[book]?.transfer(offer(place), by: "mac", nowMs: 0, durationsMs: []) })
        engine.stopBegun()
        #expect(!engine.isPlaying)
        #expect(engine.library == before)
        #expect(engine.position == TrackPosition(track: 0, offsetMs: 500))
    }
}

@MainActor @Test func readinessNoticesTheFileAndTheDevice() async throws {
    try await withBook { engine, _, files, _ in
        let place = TrackPosition(track: 1, offsetMs: 0)
        #expect(await readiness(engine, place) == nil)
        try Data("other".utf8).write(to: files[1])
        #expect(await readiness(engine, place) == .copyDiffers)
        try FileManager.default.removeItem(at: files[1])
        #expect(await readiness(engine, place) == .fileUnavailable)
    }
    try await withBook(refusal: .lidClosed) { engine, _, _, _ in
        #expect(await readiness(engine, .start) == .lidClosed)
    }
}

@MainActor @Test func jumpOverAnUnreadableFileIsNoSound() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    try Data("damaged".utf8).write(to: files[1])
    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true) { nil }
    await engine.open(files)
    #expect(await happens { engine.openBook != nil })
    var hasGrown = false
    let (changes, continuation) = AsyncStream.makeStream(of: PlayerChange.self)
    engine.onChange = { continuation.yield($0) }
    engine.begin(at: TrackPosition(track: 1, offsetMs: 0), ratePercent: 100) { hasGrown = true }
    // Without the end of the attempt the queue would play the third file until the time runs out.
    #expect(await finishes { for await change in changes where change == .disturbed { break } })
    #expect(!hasGrown)
    engine.stopBegun()
}

@MainActor @Test func playWaitsWhenSynchronizationTakesItOver() async throws {
    try await withBook { engine, _, _, _ in
        engine.onPlayRequest = { true }
        await engine.play()
        #expect(!engine.isPlaying)
        engine.startListening()
        #expect(await happens { engine.isPlaying })
        engine.pause()
    }
}
