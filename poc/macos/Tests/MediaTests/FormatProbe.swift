import AVFoundation
import Foundation
import Testing
@testable import Media

/// Measurements for the PoC report, not a regression test. Runs only with POC_SAMPLES set to an absolute path of a
/// book folder. When the folder holds "5 pcm.wav" from make-samples.sh, seeks are also compared with its content.
private let samples = ProcessInfo.processInfo.environment["POC_SAMPLES"].map { URL(filePath: $0) }

private func book() throws -> [URL] {
    try FileManager.default.contentsOfDirectory(at: #require(samples), includingPropertiesForKeys: nil)
        .filter { ["m4b", "m4a", "mp3", "wav"].contains($0.pathExtension.lowercased()) }
        .sorted { $0.path.localizedStandardCompare($1.path) == .orderedAscending }
}

/// Decodes to 44.1 kHz mono from `start`, the way the player reads the file.
private func decode(_ url: URL, from start: Double = 0, seconds: Double? = nil) async throws -> (at: Double, pcm: [Float]) {
    let asset = AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
    let track = try #require(try await asset.loadTracks(withMediaType: .audio).first)
    let reader = try AVAssetReader(asset: asset)
    reader.timeRange = CMTimeRange(
        start: CMTime(seconds: start, preferredTimescale: 44_100),
        duration: seconds.map { CMTime(seconds: $0, preferredTimescale: 44_100) } ?? .positiveInfinity)
    let output = AVAssetReaderTrackOutput(track: track, outputSettings: [
        AVFormatIDKey: kAudioFormatLinearPCM, AVLinearPCMBitDepthKey: 32, AVLinearPCMIsFloatKey: true,
        AVLinearPCMIsBigEndianKey: false, AVLinearPCMIsNonInterleaved: false, AVSampleRateKey: 44_100,
        AVNumberOfChannelsKey: 1,
    ])
    reader.add(output)
    #expect(reader.startReading())
    var at: Double?
    var pcm: [Float] = []
    while let buffer = output.copyNextSampleBuffer() {
        at = at ?? buffer.presentationTimeStamp.seconds
        let data = try #require(buffer.dataBuffer)
        pcm += try data.dataBytes().withUnsafeBytes { Array($0.bindMemory(to: Float.self)) }
    }
    #expect(reader.status == .completed)
    return (try #require(at), pcm)
}

/// Where in the reference the decoded content sits. Nil when nothing matches.
private func contentMs(_ found: (at: Double, pcm: [Float]), reference: [Float]) -> Double? {
    let window = Array(found.pcm.prefix(8_192))
    let expected = Int(found.at * 44_100)
    let reach = 44_100 * 12
    var best = (score: Float(0), lag: 0)
    let energy = window.reduce(0) { $0 + $1 * $1 }
    for start in max(0, expected - reach)...min(reference.count - window.count, expected + reach) {
        var dot: Float = 0
        var power: Float = 0
        reference.withUnsafeBufferPointer { r in
            window.withUnsafeBufferPointer { w in
                // A sparse first pass is enough to reject noise at the wrong lag.
                var i = 0
                while i < w.count { dot += w[i] * r[start + i]; power += r[start + i] * r[start + i]; i += 8 }
            }
        }
        let score = dot / max(1e-9, (power * energy / 8).squareRoot())
        if score > best.score { best = (score, start - expected) }
    }
    return best.score > 0.5 ? Double(expected + best.lag) / 44.1 : nil
}

@Test(.enabled(if: samples != nil)) func probeFiles() async throws {
    let files = try book()
    let reference = try await files.first { $0.lastPathComponent == "5 pcm.wav" }.asyncMap { try await decode($0).pcm }
    print("| Plik | Długość w aplikacji | Długość ścieżki audio | Zdekodowano | Żądane>znacznik>treść | Rozdziały |")
    for file in files {
        let asset = AVURLAsset(url: file, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
        let duration = try await asset.load(.duration).seconds
        let audio = try #require(try await asset.loadTracks(withMediaType: .audio).first)
        let trackLength = try await audio.load(.timeRange).duration.seconds
        let decoded = Double(try await decode(file).pcm.count) / 44_100
        var seeks: [String] = []
        if let reference {
            for share in [0.1, 0.37, 0.5, 0.83, 0.97] {
                let found = try await decode(file, from: duration * share, seconds: 0.5)
                let content = contentMs(found, reference: reference).map { String(format: "%.0f", $0) } ?? "brak"
                seeks.append(String(format: "%.0f>%.0f>", duration * share * 1000, found.at * 1000) + content)
            }
        }
        // Asking for "pl" returns nothing when the file tags its chapters with another language or none.
        let languages = try await asset.load(.availableChapterLocales).map(\.identifier)
        let groups = try await asset.loadChapterMetadataGroups(bestMatchingPreferredLanguages: languages)
        var chapters: [String] = []
        for group in groups {
            let title = try await group.items.first?.load(.stringValue) ?? "?"
            chapters.append("\(title) \(Int(group.timeRange.start.seconds * 1000))")
        }
        print("| \(file.lastPathComponent) | \(Int((duration * 1000).rounded())) | \(Int((trackLength * 1000).rounded())) "
            + "| \(Int((decoded * 1000).rounded())) "
            + "| \(seeks.joined(separator: ", ")) | \(chapters.joined(separator: ", ")) |")
    }
}

/// Muted playback of the whole book: speed, every file boundary, and resuming in every file.
@MainActor @Test(.enabled(if: samples != nil)) func probePlayback() async throws {
    let files = try book()
    let state = FileManager.default.temporaryDirectory.appending(path: "poc-\(UUID())/state.json")
    defer { try? FileManager.default.removeItem(at: state.deletingLastPathComponent()) }
    let engine = PlayerEngine(stateFile: state, muted: true)
    await engine.open(files)
    var start: Int64 = 0
    print("| Plik | Prędkość zmierzona przy 0,5 / 1 / 1,5 / 3 | Przejście do następnego | Wznowienie po restarcie |")
    for track in files.indices {
        let duration = try #require(engine.durationsMs[track])
        var speeds: [String] = []
        for rate: Float in [0.5, 1, 1.5, 3] {
            engine.setRate(rate)
            await engine.seek(toGlobal: start + duration / 2)
            await engine.play()
            // Skip the start-up. The position moves in steps of 250 ms of the recording, so measure for longer.
            try await Task.sleep(for: .seconds(1.5))
            let from = (engine.position.offsetMs, ContinuousClock.now)
            try await Task.sleep(for: .seconds(10))
            let moved = Double(engine.position.offsetMs - from.0)
            speeds.append(String(format: "%.2f", moved / ((ContinuousClock.now - from.1) / .milliseconds(1))))
            engine.pause()
            #expect(engine.position.track == track)
        }
        let stopped = engine.globalMs
        let restarted = PlayerEngine(stateFile: state, muted: true)
        await restarted.restore()
        let restored = restarted.globalMs == stopped && restarted.rate == 3 && !restarted.isPlaying
        await restarted.play()
        try await Task.sleep(for: .seconds(1.5))
        restarted.pause()
        let continued = try #require(restarted.globalMs) - (try #require(stopped))

        engine.setRate(1.5)
        await engine.seek(toGlobal: start + duration - 2_000)
        await engine.play()
        try await Task.sleep(for: .seconds(4))
        let crossed = track == files.count - 1
            ? (engine.isPlaying ? "gra dalej" : "koniec \(engine.position.offsetMs)")
            : "plik \(engine.position.track + 1), \(engine.position.offsetMs) ms"
        engine.pause()
        print("| \(files[track].lastPathComponent) | \(speeds.joined(separator: " / ")) | \(crossed) "
            + "| \(restored ? "zgodne" : "NIEZGODNE"), dalej +\(continued) ms |")
        #expect(engine.error == nil)
        start += duration
    }
}

extension Optional {
    fileprivate func asyncMap<T>(_ transform: (Wrapped) async throws -> T) async rethrows -> T? {
        guard let self else { return nil }
        return try await transform(self)
    }
}
