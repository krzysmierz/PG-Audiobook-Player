import AVFoundation
import Foundation
import Testing
@testable import Media

/// Three WAV files of 2 s, 3 s and 4 s, so the third one starts at 5 000 ms.
private func makeBook(in dir: URL) throws -> [URL] {
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let format = AVAudioFormat(standardFormatWithSampleRate: 44_100, channels: 1)!
    return try [2, 3, 4].map { seconds in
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
    let dir = FileManager.default.temporaryDirectory.appending(path: "poc-\(UUID())")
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
