import AVFoundation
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
