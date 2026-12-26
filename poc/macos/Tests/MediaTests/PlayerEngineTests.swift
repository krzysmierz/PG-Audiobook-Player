import AVFoundation
import Domain
import Foundation
import Testing
@testable import Media

/// By default three WAV files of 2 s, 3 s and 4 s, so the third one starts at 5 000 ms.
private func makeBook(in dir: URL, seconds: [Int] = [2, 3, 4]) throws -> [URL] {
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let format = AVAudioFormat(standardFormatWithSampleRate: 44_100, channels: 1)!
    return try seconds.map { seconds in
        let url = dir.appending(path: "\(seconds).wav")
        let file = try AVAudioFile(forWriting: url, settings: [
            AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: 44_100, AVNumberOfChannelsKey: 1,
            AVLinearPCMBitDepthKey: 16,
        ])
        let frames = AVAudioFrameCount(44_100 * seconds)
        let buffer = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frames)!
        buffer.frameLength = frames
        try file.write(from: buffer)
        return url
    }
}

@MainActor @Test func resumesInThirdFileAfterRestart() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")

    let first = PlayerEngine(stateFile: stateFile, muted: true)
    await first.open(try makeBook(in: dir))
    #expect(first.durationsMs == [2000, 3000, 4000])
    first.setRate(1.5)
    await first.seek(toGlobal: 4_700)
    await first.play()
    try await Task.sleep(for: .seconds(1.5))
    first.pause()
    let stopped = try #require(first.globalMs)
    #expect(first.position.track == 2)
    #expect((5_000...7_200).contains(stopped))

    let second = PlayerEngine(stateFile: stateFile, muted: true)
    await second.restore()
    #expect(second.globalMs == stopped)
    #expect(second.rate == 1.5)
    #expect(!second.isPlaying)
}

private func temporaryDirectory() -> URL {
    FileManager.default.temporaryDirectory.appending(path: "poc-\(UUID())")
}

private func write(_ state: SavedState, to file: URL) throws { try JSONEncoder().encode(state).write(to: file) }

private func read(_ file: URL) throws -> SavedState {
    try JSONDecoder().decode(SavedState.self, from: Data(contentsOf: file))
}

/// Waits for the engine to stop by itself, at most 5 s.
@MainActor private func waitUntilStopped(_ engine: PlayerEngine) async throws {
    for _ in 0..<50 where engine.isPlaying { try await Task.sleep(for: .milliseconds(100)) }
}

@MainActor @Test func reachedInterruptionDoesNotMoveRewindBoundary() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")
    let files = try makeBook(in: dir)
    try write(
        SavedState(
            files: files, track: 1, offsetMs: 1_500, rate: 1, interruptionMs: 1_500,
            pausedAt: .now.addingTimeInterval(-300)),
        to: stateFile)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    await engine.restore()
    await engine.play()
    engine.pause()
    #expect(engine.position.track == 1)
    #expect(engine.position.offsetMs < 500)
}

@MainActor @Test func skipStopsAtEndAndKeepsInterruptionWhenNothingMoves() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")
    try write(
        SavedState(files: try makeBook(in: dir), track: 0, offsetMs: 0, rate: 1, interruptionMs: 1_000, pausedAt: .now),
        to: stateFile)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    await engine.restore()
    await engine.skip(byMs: -15_000)
    engine.save()
    #expect(try read(stateFile).interruptionMs == 1_000)

    await engine.seek(toGlobal: 6_000)
    await engine.skip(byMs: 15_000)
    #expect(engine.globalMs == 9_000)
}

@MainActor @Test func stopsAtEndAndStartsOver() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(try makeBook(in: dir))
    await engine.seek(toGlobal: 8_500)
    await engine.play()
    try await waitUntilStopped(engine)
    #expect(!engine.isPlaying)
    #expect(engine.globalMs == 9_000)

    await engine.play()
    #expect(engine.isPlaying)
    #expect(engine.position.track == 0)
    engine.pause()
}

@MainActor @Test func unreadableFileStopsPlaybackAndKeepsErrorAfterSave() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    let missing = try Data(contentsOf: files[1])
    try FileManager.default.removeItem(at: files[1])

    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(files)
    engine.save()
    #expect(engine.error?.contains("Nieznana długość") == true)

    await engine.seek(toGlobal: 1_500)
    await engine.play()
    try await waitUntilStopped(engine)
    engine.save()
    #expect(!engine.isPlaying)
    #expect(engine.position.track == 1)
    #expect(engine.error?.contains("3.wav") == true)

    try missing.write(to: files[1])
    await engine.play()
    try await Task.sleep(for: .milliseconds(500))
    #expect(engine.isPlaying)
    #expect(engine.position.track == 1)
    #expect(engine.error?.contains("3.wav") != true)
    engine.pause()
}

/// False when the operation takes longer than 10 s. A hung AVFoundation call cannot be cancelled, so it is left behind.
@MainActor private func finishes(_ operation: @escaping @MainActor () async -> Void) async -> Bool {
    let (results, continuation) = AsyncStream.makeStream(of: Bool.self)
    Task { @MainActor in
        await operation()
        continuation.yield(true)
    }
    let limit = Task {
        try await Task.sleep(for: .seconds(10))
        continuation.yield(false)
    }
    defer { limit.cancel() }
    for await result in results { return result }
    return false
}

/// The condition is checked again whenever an engine property it has read changes.
@MainActor private func happens(_ condition: @escaping @MainActor () -> Bool) async -> Bool {
    await finishes {
        while !condition() {
            await withCheckedContinuation { change in
                withObservationTracking { _ = condition() } onChange: { change.resume() }
            }
        }
    }
}

@MainActor @Test(arguments: 0...2)
func missingFileCanBeRetriedAndResumedFromKeptPosition(missing: Int) async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")
    let files = try makeBook(in: dir, seconds: [1, 2, 3])
    let contents = try Data(contentsOf: files[missing])
    try FileManager.default.removeItem(at: files[missing])
    try write(
        SavedState(files: files, track: missing, offsetMs: 400, rate: 1, interruptionMs: nil, pausedAt: .now),
        to: stateFile)
    let kept = TrackPosition(track: missing, offsetMs: 400)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    try #require(await finishes { await engine.restore() })
    for _ in 0..<3 {
        try #require(await finishes { await engine.play() })
        try #require(await happens { !engine.isPlaying })
        #expect(engine.position == kept)
        #expect(engine.error?.contains(files[missing].lastPathComponent) == true)
    }
    #expect(try read(stateFile).offsetMs == 400)

    try contents.write(to: files[missing])
    try #require(await finishes { await engine.play() })
    try #require(await happens { engine.position.track == missing && engine.position.offsetMs > 400 })
    #expect(engine.isPlaying)
    #expect(engine.durationsMs == [1_000, 2_000, 3_000])
    #expect(engine.error == nil)
    engine.pause()
}

@MainActor @Test func recoveredFileRestoresBookTimeAndReplay() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir, seconds: [1, 2, 3])
    let contents = try Data(contentsOf: files[1])
    try FileManager.default.removeItem(at: files[1])

    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(files)
    engine.setRate(3)
    await engine.play()
    try #require(await happens { !engine.isPlaying })
    #expect(engine.position == TrackPosition(track: 1, offsetMs: 0))
    try #require(await finishes { await engine.play() })
    try #require(await happens { !engine.isPlaying })
    #expect(engine.position == TrackPosition(track: 1, offsetMs: 0))

    try contents.write(to: files[1])
    try #require(await finishes { await engine.play() })
    try #require(await happens { !engine.isPlaying })
    #expect(engine.durationsMs == [1_000, 2_000, 3_000])
    #expect(engine.globalMs == 6_000)
    #expect(engine.error == nil)

    try #require(await finishes { await engine.play() })
    #expect(engine.isPlaying)
    #expect(engine.position.track == 0)
    engine.pause()
}

@MainActor @Test func playAfterEndStartsOverWithoutAllDurations() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")
    let files = try makeBook(in: dir, seconds: [1, 2, 3])
    try FileManager.default.removeItem(at: files[1])
    try write(
        SavedState(files: files, track: 2, offsetMs: 2_800, rate: 1, interruptionMs: nil, pausedAt: .now), to: stateFile)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    await engine.restore()
    await engine.play()
    try #require(await happens { !engine.isPlaying })
    #expect(engine.durationsMs == [1_000, nil, 3_000])
    #expect(engine.position == TrackPosition(track: 2, offsetMs: 3_000))

    try #require(await finishes { await engine.play() })
    #expect(engine.isPlaying)
    #expect(engine.position.track == 0)
    engine.pause()
}

@MainActor @Test func fileRecoveredBeforeItIsReachedPlaysWithoutStopping() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir, seconds: [1, 2, 3])
    let contents = try Data(contentsOf: files[1])
    try FileManager.default.removeItem(at: files[1])

    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(files)
    await engine.play()
    // Reaching the middle of the first file leaves time to preload the missing one.
    try #require(await happens { engine.position.offsetMs > 400 })
    engine.pause()
    try contents.write(to: files[1])
    try #require(await finishes { await engine.play() })
    try #require(await happens { !engine.isPlaying || engine.position.track == 1 && engine.position.offsetMs > 0 })
    #expect(engine.isPlaying)
    #expect(engine.durationsMs == [1_000, 2_000, 3_000])
    engine.pause()
}

@MainActor @Test(arguments: ["{broken", #"{"files":["file:///a.wav"],"track":7,"offsetMs":0,"rate":1,"pausedAt":0}"#])
func unreadableStateIsReportedAndPreserved(contents: String) async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let files = try makeBook(in: dir)
    let stateFile = dir.appending(path: "state.json")
    try Data(contents.utf8).write(to: stateFile)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    await engine.restore()
    #expect(engine.error != nil)
    #expect(engine.files.isEmpty)

    await engine.open(files)
    #expect(engine.error == nil)
    #expect(try read(stateFile).files == files)
    let saved = try FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)
        .filter { $0.lastPathComponent.contains("uszkodzony") }
    #expect(try saved.map { try String(contentsOf: $0, encoding: .utf8) } == [contents])
}

// Silent mono MPEG-1 Layer III frames at 64 and 128 kb/s, 44.1 kHz.
private let lowFrame = Data([0xFF, 0xFB, 0x50, 0xC0] + [UInt8](repeating: 0, count: 204))
private let highFrame = Data([0xFF, 0xFB, 0x90, 0xC0] + [UInt8](repeating: 0, count: 413))

private func repeated(_ frame: Data, _ count: Int) -> Data {
    (0..<count).reduce(into: Data()) { data, _ in data.append(frame) }
}

/// The table promises 1000 frames, the file holds 100, so 2 612 ms.
private func cutMp3() -> Data {
    var xing = lowFrame
    xing.replaceSubrange(21..<33, with: Data("Xing".utf8) + [0, 0, 0, 1, 0, 0, 3, 0xE8])
    return xing + repeated(lowFrame, 100)
}

@MainActor @Test func mp3TimeFollowsTheFramesInsteadOfTheHeader() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let files = [
        ("1 without header.mp3", repeated(lowFrame, 78) + repeated(highFrame, 78)),
        ("2 cut.mp3", cutMp3()),
        ("3 plain.mp3", repeated(highFrame, 100)),
    ].map { (dir.appending(path: $0), $1) }
    for (url, data) in files { try data.write(to: url) }

    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(files.map(\.0))
    #expect(engine.durationsMs == [4_075, 2_612, 2_612])
    await engine.seek(toGlobal: 4_075 + 1_500)
    await engine.play()
    // The cut file has to give way to the next one at its real end.
    #expect(await happens { engine.position.track == 2 })
    engine.pause()
    #expect(engine.error == nil)
    #expect(try #require(engine.globalMs) < 4_075 + 2_612 + 2_000)
}

@MainActor @Test func positionSavedPastTheRealEndDoesNotSkipIntoTheNextFile() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let files = ["1 cut.mp3", "2 plain.mp3"].map { dir.appending(path: $0) }
    try cutMp3().write(to: files[0])
    try repeated(lowFrame, 1_000).write(to: files[1])
    let stateFile = dir.appending(path: "state.json")
    try write(
        SavedState(files: files, track: 0, offsetMs: 20_000, rate: 1, interruptionMs: nil, pausedAt: .now), to: stateFile)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    await engine.restore()
    #expect(engine.globalMs == 2_612)
    await engine.skip(byMs: -1_000)
    #expect(engine.position == TrackPosition(track: 0, offsetMs: 1_612))
}

@MainActor @Test func fileRecoveredBeforePlayLimitsTheSavedPosition() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let files = ["1 cut.mp3", "2 plain.mp3"].map { dir.appending(path: $0) }
    try repeated(lowFrame, 1_000).write(to: files[1])
    let stateFile = dir.appending(path: "state.json")
    try write(
        SavedState(
            files: files, track: 0, offsetMs: 20_000, rate: 1, interruptionMs: nil, pausedAt: .now.addingTimeInterval(-60)),
        to: stateFile)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    await engine.restore()
    #expect(engine.position.offsetMs == 20_000)
    try cutMp3().write(to: files[0])
    // Two requests at once, as from a repeated click while the file is being measured.
    async let first: Void = engine.play()
    async let second: Void = engine.play()
    _ = await (first, second)
    engine.pause()
    #expect(engine.position.track == 0)
    #expect(engine.position.offsetMs < 1_000)
}

@MainActor @Test func pauseCancelsAStartThatStillWaits() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(try makeBook(in: dir) + [dir.appending(path: "missing.mp3")])
    let start = Task { await engine.play() }
    await Task.yield()
    engine.pause()
    await start.value
    #expect(!engine.isPlaying)
}

@MainActor @Test func recoveredCutMp3EndsAtItsLastFrame() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let files = ["1 cut.mp3", "2 plain.mp3"].map { dir.appending(path: $0) }
    try repeated(lowFrame, 1_000).write(to: files[1])

    let engine = PlayerEngine(stateFile: dir.appending(path: "state.json"), muted: true)
    await engine.open(files)
    try cutMp3().write(to: files[0])
    await engine.play()
    #expect(await happens { engine.position.track == 1 })
    #expect(engine.durationsMs.first == 2_612)
    engine.pause()
}

@MainActor @Test func latestOpenWins() async throws {
    let dir = temporaryDirectory()
    defer { try? FileManager.default.removeItem(at: dir) }
    let stateFile = dir.appending(path: "state.json")
    let book = try makeBook(in: dir)
    let other = try makeBook(in: dir.appending(path: "other"), seconds: [4])
    try write(
        SavedState(files: book, track: 2, offsetMs: 1_000, rate: 2, interruptionMs: 7_000, pausedAt: .now), to: stateFile)

    let engine = PlayerEngine(stateFile: stateFile, muted: true)
    let restoring = Task { @MainActor in await engine.restore() }
    let first = Task { @MainActor in await engine.open(book) }
    let second = Task { @MainActor in await engine.open(other) }
    await restoring.value
    await first.value
    await second.value

    #expect(engine.files == other)
    #expect(engine.durationsMs == [4_000])
    #expect(engine.globalMs == 0)
    let state = try read(stateFile)
    #expect(state.files == other)
    #expect(state.track == 0 && state.offsetMs == 0 && state.interruptionMs == nil)
}
