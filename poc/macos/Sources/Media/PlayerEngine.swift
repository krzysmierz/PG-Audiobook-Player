import AVFoundation
import Domain
import Foundation

public struct SavedState: Codable, Equatable, Sendable {
    public var files: [URL]
    public var track: Int
    public var offsetMs: Int64
    public var rate: Float
    public var interruptionMs: Int64?
    public var pausedAt: Date
}

@MainActor @Observable
public final class PlayerEngine {
    public private(set) var files: [URL] = []
    public private(set) var durationsMs: [Int64?] = []
    public private(set) var position = TrackPosition(track: 0, offsetMs: 0)
    public private(set) var isPlaying = false
    public private(set) var error: String?
    public private(set) var rate: Float = 1

    @ObservationIgnored private let player = AVQueuePlayer()
    @ObservationIgnored private let stateFile: URL
    @ObservationIgnored private var itemTracks: [ObjectIdentifier: Int] = [:]
    @ObservationIgnored private var interruptionMs: Int64?
    @ObservationIgnored private var pausedAt = Date.now
    @ObservationIgnored private var lastSave = Date.distantPast
    @ObservationIgnored private var observer: Any?

    public init(stateFile: URL, muted: Bool = false) {
        self.stateFile = stateFile
        player.isMuted = muted
        observer = player.addPeriodicTimeObserver(
            forInterval: CMTime(value: 1, timescale: 4), queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.tick() }
        }
    }

    public var globalMs: Int64? { Domain.globalPosition(durationsMs: durationsMs, at: position) }

    public func open(_ urls: [URL]) async {
        await load(urls, at: TrackPosition(track: 0, offsetMs: 0))
        onPositionChosen()
    }

    public func restore() async {
        guard let data = try? Data(contentsOf: stateFile) else { return }
        do {
            let state = try JSONDecoder().decode(SavedState.self, from: data)
            rate = state.rate
            interruptionMs = state.interruptionMs
            pausedAt = state.pausedAt
            await load(state.files, at: TrackPosition(track: state.track, offsetMs: state.offsetMs))
        } catch {
            self.error = "Nie można odczytać zapisanego stanu: \(error.localizedDescription)"
        }
    }

    public func play() async {
        guard !files.isEmpty, !isPlaying else { return }
        if let global = globalMs {
            // PoC files have no chapters yet, so the file start is the rewind boundary.
            let anchorTrack = interruptionMs.flatMap { trackPosition(durationsMs: durationsMs, globalMs: $0)?.track }
            let boundary = Domain.globalPosition(
                durationsMs: durationsMs, at: TrackPosition(track: anchorTrack ?? position.track, offsetMs: 0))
            let pauseMs = Int64(max(0, Date.now.timeIntervalSince(pausedAt)) * 1000)
            let resumed = resumeAfterPause(
                positionMs: global, interruptionMs: interruptionMs, pauseMs: pauseMs, boundaryMs: boundary ?? 0)
            interruptionMs = resumed.interruptionMs
            if resumed.positionMs != global { await move(toGlobal: resumed.positionMs) }
        }
        player.rate = rate
        isPlaying = true
    }

    public func pause() {
        player.pause()
        readPosition()
        isPlaying = false
        pausedAt = .now
        save()
    }

    public func skip(byMs delta: Int64) async {
        guard let global = globalMs else { return }
        await seek(toGlobal: max(0, global + delta))
    }

    public func seek(toGlobal target: Int64) async {
        await move(toGlobal: target)
        if isPlaying { player.rate = rate }
        onPositionChosen()
    }

    /// The pause counts from the last chosen place, so resuming never rewinds away from it.
    private func onPositionChosen() {
        interruptionMs = nil
        pausedAt = .now
        save()
    }

    public func setRate(_ value: Float) {
        rate = value
        if isPlaying { player.rate = value }
        save()
    }

    public func save() {
        guard !files.isEmpty else { return }
        lastSave = .now
        let state = SavedState(
            files: files, track: position.track, offsetMs: position.offsetMs, rate: rate,
            interruptionMs: interruptionMs, pausedAt: isPlaying ? .now : pausedAt)
        do {
            try FileManager.default.createDirectory(
                at: stateFile.deletingLastPathComponent(), withIntermediateDirectories: true)
            try JSONEncoder().encode(state).write(to: stateFile, options: .atomic)
            error = nil
        } catch {
            self.error = "Pozycja nie została zapisana: \(error.localizedDescription)"
        }
    }

    private func load(_ urls: [URL], at start: TrackPosition) async {
        player.pause()
        isPlaying = false
        files = urls
        durationsMs = []
        for url in urls {
            let duration = try? await asset(url).load(.duration)
            durationsMs.append(duration.flatMap { $0.isNumeric ? Int64(($0.seconds * 1000).rounded()) : nil })
        }
        if durationsMs.contains(where: { $0 == nil }) {
            error = "Nieznana długość co najmniej jednego pliku"
        }
        await cue(start)
    }

    private func move(toGlobal target: Int64) async {
        guard let destination = trackPosition(durationsMs: durationsMs, globalMs: target) else { return }
        if destination.track == position.track, let item = player.currentItem {
            await item.seek(to: time(destination.offsetMs), toleranceBefore: .zero, toleranceAfter: .zero)
            position = destination
        } else {
            await cue(destination)
        }
    }

    private func cue(_ start: TrackPosition) async {
        player.removeAllItems()
        itemTracks = [:]
        for index in files.indices.dropFirst(start.track) {
            let item = AVPlayerItem(asset: asset(files[index]))
            item.audioTimePitchAlgorithm = .timeDomain
            itemTracks[ObjectIdentifier(item)] = index
            player.insert(item, after: nil)
        }
        position = start
        await player.currentItem?.seek(to: time(start.offsetMs), toleranceBefore: .zero, toleranceAfter: .zero)
    }

    private func tick() {
        guard isPlaying else { return }
        if player.currentItem == nil {
            let last = files.count - 1
            position = TrackPosition(track: last, offsetMs: (durationsMs[last] ?? nil) ?? position.offsetMs)
            isPlaying = false
            pausedAt = .now
            save()
            return
        }
        if player.currentItem?.status == .failed {
            error = player.currentItem?.error?.localizedDescription ?? "Błąd odczytu pliku"
            pause()
            return
        }
        readPosition()
        // At most 5 s of the book may be lost in a crash, so faster playback saves more often.
        if Date.now.timeIntervalSince(lastSave) >= 5 / Double(max(rate, 1)) { save() }
    }

    private func readPosition() {
        guard let item = player.currentItem, let track = itemTracks[ObjectIdentifier(item)] else { return }
        let seconds = item.currentTime().seconds
        guard seconds.isFinite else { return }
        position = TrackPosition(track: track, offsetMs: Int64((seconds * 1000).rounded()))
    }

    private func asset(_ url: URL) -> AVURLAsset {
        AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
    }

    private func time(_ ms: Int64) -> CMTime { CMTime(value: ms, timescale: 1000) }
}
