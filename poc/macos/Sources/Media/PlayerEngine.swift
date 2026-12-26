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

private struct InvalidState: Error {}

@MainActor @Observable
public final class PlayerEngine {
    public private(set) var files: [URL] = []
    public private(set) var durationsMs: [Int64?] = []
    public private(set) var position = TrackPosition(track: 0, offsetMs: 0)
    public private(set) var isPlaying = false
    public private(set) var isLoading = false
    public private(set) var rate: Float = 1
    private var stateError: String?
    private var playbackError: String?

    @ObservationIgnored private let player = AVQueuePlayer()
    @ObservationIgnored private let stateFile: URL
    @ObservationIgnored private var items: [(track: Int, item: AVPlayerItem)] = []
    @ObservationIgnored private var interruptionMs: Int64?
    @ObservationIgnored private var pausedAt = Date.now
    @ObservationIgnored private var lastSave = Date.distantPast
    @ObservationIgnored private var stateUnreadable = false
    @ObservationIgnored private var loadRequest = 0
    @ObservationIgnored private var loadedBook = 0
    @ObservationIgnored private var playRequest = 0
    @ObservationIgnored private var pendingSeeks = 0
    @ObservationIgnored private var timeObserver: Any?
    @ObservationIgnored private var itemObserver: NSKeyValueObservation?

    public init(stateFile: URL, muted: Bool = false) {
        self.stateFile = stateFile
        player.isMuted = muted
        timeObserver = player.addPeriodicTimeObserver(
            forInterval: CMTime(value: 1, timescale: 4), queue: .main
        ) { [weak self] _ in
            MainActor.assumeIsolated { self?.tick() }
        }
        // The time observer goes silent once the queue runs out, so the end is only visible here.
        itemObserver = player.observe(\.currentItem) { [weak self] _, _ in
            Task { @MainActor in self?.update() }
        }
    }

    isolated deinit {
        if let timeObserver { player.removeTimeObserver(timeObserver) }
    }

    public var globalMs: Int64? { Domain.globalPosition(durationsMs: durationsMs, at: position) }

    public var error: String? {
        let unknownDuration = durationsMs.contains(nil) ? "Nieznana długość co najmniej jednego pliku" : nil
        let errors = [stateError, playbackError, unknownDuration].compactMap { $0 }
        return errors.isEmpty ? nil : errors.joined(separator: "\n")
    }

    public func open(_ urls: [URL]) async {
        guard let durations = await measure(urls) else { return }
        show(
            SavedState(files: urls, track: 0, offsetMs: 0, rate: rate, interruptionMs: nil, pausedAt: .now),
            durationsMs: durations)
        save()
        await move(to: position)
    }

    /// Does nothing once any book has been requested, so a slow restore never replaces the user's choice.
    public func restore() async {
        guard loadRequest == 0, FileManager.default.fileExists(atPath: stateFile.path) else { return }
        let state: SavedState
        do {
            state = try JSONDecoder().decode(SavedState.self, from: Data(contentsOf: stateFile))
            guard state.files.indices.contains(state.track), state.offsetMs >= 0, state.rate > 0 else {
                throw InvalidState()
            }
        } catch {
            stateUnreadable = true
            stateError = "Nie udało się odczytać zapisanej pozycji. Oryginalny plik zostanie zachowany."
            return
        }
        guard let durations = await measure(state.files) else { return }
        show(state, durationsMs: durations)
        limitPositionToFile()
        await move(to: position)
    }

    public func play() async {
        guard !files.isEmpty, !isPlaying else { return }
        playRequest += 1
        let request = playRequest
        let book = loadedBook
        playbackError = nil
        let recovered = await measureMissingFiles()
        guard book == loadedBook, request == playRequest else { return }
        use(recovered)
        // Only the last file decides, so an unknown duration elsewhere does not block starting over.
        if position.track == files.count - 1, let end = durationsMs[position.track], position.offsetMs >= end {
            await seek(toGlobal: 0)
        } else {
            let pauseMs = Int64(max(0, Date.now.timeIntervalSince(pausedAt)) * 1000)
            let resumed = resumeInBook(
                durationsMs: durationsMs, position: position, interruptionMs: interruptionMs, pauseMs: pauseMs)
            if let resumed {
                interruptionMs = resumed.interruptionMs
                if resumed.positionMs != globalMs,
                    let target = trackPosition(durationsMs: durationsMs, globalMs: resumed.positionMs)
                {
                    await move(to: target)
                }
            }
        }
        // The queue drops files it cannot read, so a retry has to put them back.
        if book == loadedBook, needsNewQueue(for: position.track) { await move(to: position) }
        guard book == loadedBook, request == playRequest else { return }
        player.rate = rate
        isPlaying = true
        update()
    }

    public func pause() {
        // Also cancels a start that still waits for its files.
        playRequest += 1
        player.pause()
        update()
        if isPlaying { stop() }
    }

    public func skip(byMs delta: Int64) async {
        guard let target = skipTarget(durationsMs: durationsMs, from: position, byMs: delta) else { return }
        await seek(toGlobal: target)
    }

    public func seek(toGlobal target: Int64) async {
        guard let destination = trackPosition(durationsMs: durationsMs, globalMs: target) else { return }
        let book = loadedBook
        // The pause counts from the last chosen place, so resuming never rewinds away from it.
        interruptionMs = nil
        pausedAt = .now
        playbackError = nil
        await move(to: destination)
        guard book == loadedBook else { return }
        save()
        if isPlaying {
            player.rate = rate
            update()
        }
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
            try setAsideUnreadableState()
            try JSONEncoder().encode(state).write(to: stateFile, options: .atomic)
            stateError = nil
        } catch {
            stateError = "Pozycja nie została zapisana: \(error.localizedDescription)"
        }
    }

    private func setAsideUnreadableState() throws {
        guard stateUnreadable else { return }
        if FileManager.default.fileExists(atPath: stateFile.path) {
            let name = "\(stateFile.lastPathComponent).uszkodzony-\(Int64(Date.now.timeIntervalSince1970 * 1000))"
            try FileManager.default.moveItem(
                at: stateFile, to: stateFile.deletingLastPathComponent().appending(path: name))
        }
        stateUnreadable = false
    }

    /// Nil when a newer request has replaced this one. The current book stays usable in the meantime.
    private func measure(_ urls: [URL]) async -> [Int64?]? {
        loadRequest += 1
        let request = loadRequest
        isLoading = true
        var durations: [Int64?] = []
        for url in urls {
            let duration = await durationMs(url)
            guard request == loadRequest else { return nil }
            durations.append(duration)
        }
        isLoading = false
        return durations
    }

    /// Files missing when the book was opened may be back by now.
    private func measureMissingFiles() async -> [Int: Int64] {
        var found: [Int: Int64] = [:]
        // A copy, because another book can be opened in the meantime.
        let known = durationsMs
        for (track, url) in files.enumerated() where known[track] == nil {
            found[track] = await durationMs(url)
        }
        return found
    }

    /// The queue has to be built again with the new ends, because AVFoundation can stall at an end set during playback.
    private func use(_ recovered: [Int: Int64]) {
        let recovered = recovered.filter { durationsMs[$0.key] == nil }
        guard !recovered.isEmpty else { return }
        for (track, duration) in recovered { durationsMs[track] = duration }
        limitPositionToFile()
        player.removeAllItems()
        items = []
    }

    /// An earlier version counted time past the real end of a cut MP3. The interruption point then lies there too.
    private func limitPositionToFile() {
        guard let end = durationsMs[position.track], position.offsetMs > end else { return }
        position = TrackPosition(track: position.track, offsetMs: end)
        interruptionMs = nil
    }

    private func durationMs(_ url: URL) async -> Int64? {
        if let indexed = await Self.measureMp3(url) { return indexed }
        // The whole asset can be reported shorter than its audio, by 25 ms in an M4A.
        guard let audio = try? await asset(url).loadTracks(withMediaType: .audio).first else { return nil }
        return (try? await audio.load(.timeRange)).flatMap { milliseconds($0.duration) }
    }

    /// Nil when the file is not an MP3. The duration in its header can describe a longer file than the one on disk.
    private nonisolated static func mp3DurationMs(_ url: URL) -> Int64? {
        (try? Data(contentsOf: url, options: .alwaysMapped)).flatMap(indexMp3)?.durationMs
    }

    @concurrent private nonisolated static func measureMp3(_ url: URL) async -> Int64? { mp3DurationMs(url) }

    private func show(_ state: SavedState, durationsMs: [Int64?]) {
        loadedBook += 1
        player.pause()
        player.removeAllItems()
        items = []
        isPlaying = false
        playbackError = nil
        files = state.files
        self.durationsMs = durationsMs
        position = TrackPosition(track: state.track, offsetMs: state.offsetMs)
        rate = state.rate
        interruptionMs = state.interruptionMs
        pausedAt = state.pausedAt
    }

    private func move(to destination: TrackPosition) async {
        position = destination
        pendingSeeks += 1
        defer { pendingSeeks -= 1 }
        if needsNewQueue(for: destination.track) { queue(from: destination.track) }
        guard let item = items.first(where: { $0.track == destination.track })?.item else { return }
        await seek(item, to: CMTime(value: destination.offsetMs, timescale: 1000))
    }

    /// An item that failed to open never recovers, even when its file is back.
    private func needsNewQueue(for track: Int) -> Bool {
        currentTrack != track || items.contains { $0.item.status == .failed }
    }

    /// AVFoundation never completes a seek in a failed item, so the failure has to end the wait too.
    private func seek(_ item: AVPlayerItem, to time: CMTime) async {
        let (ended, continuation) = AsyncStream.makeStream(of: Never.self)
        let failure = item.observe(\.status, options: .initial) { item, _ in
            if item.status == .failed { continuation.finish() }
        }
        item.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero) { _ in continuation.finish() }
        for await _ in ended {}
        failure.invalidate()
    }

    private func queue(from track: Int) {
        player.removeAllItems()
        items = files.indices.dropFirst(track).map { index in
            let item = AVPlayerItem(asset: asset(files[index]))
            item.audioTimePitchAlgorithm = .timeDomain
            // AVFoundation trusts the header of a cut MP3 and would play silence up to the declared end.
            if let end = durationsMs[index] { item.forwardPlaybackEndTime = CMTime(value: end, timescale: 1000) }
            return (index, item)
        }
        for (_, item) in items { player.insert(item, after: nil) }
    }

    private var currentTrack: Int? {
        guard let current = player.currentItem else { return nil }
        return items.first { $0.item === current }?.track
    }

    private func tick() {
        update()
        // At most 5 s of the book may be lost in a crash, so faster playback saves more often.
        if isPlaying, Date.now.timeIntervalSince(lastSave) >= 5 / Double(max(rate, 1)) { save() }
    }

    /// Follows the queue: reads the position, stops at an unreadable file or at the end of the book.
    private func update() {
        guard isPlaying, pendingSeeks == 0 else { return }
        fillUnknownDurations()
        let reached = currentTrack ?? files.count
        // The queue silently jumps over files it cannot read.
        if let failed = items.first(where: { $0.track >= position.track && $0.item.status == .failed }),
            failed.track <= reached
        {
            if failed.track != position.track { position = TrackPosition(track: failed.track, offsetMs: 0) }
            let reason = failed.item.error?.localizedDescription ?? "nieznany błąd"
            playbackError = "Nie można odczytać pliku \(files[failed.track].lastPathComponent): \(reason)"
            stop()
        } else if let current = player.currentItem, reached < files.count {
            let seconds = current.currentTime().seconds
            guard seconds.isFinite else { return }
            position = TrackPosition(track: reached, offsetMs: Int64((max(0, seconds) * 1000).rounded()))
        } else {
            let last = files.count - 1
            position = TrackPosition(track: last, offsetMs: (durationsMs[last] ?? nil) ?? position.offsetMs)
            stop()
        }
    }

    /// A file that could not be read when the book was opened may be back by now.
    private func fillUnknownDurations() {
        for (track, item) in items where durationsMs[track] == nil && item.status == .readyToPlay {
            durationsMs[track] = Self.mp3DurationMs(files[track]) ?? milliseconds(item.duration)
        }
    }

    private func stop() {
        player.pause()
        isPlaying = false
        pausedAt = .now
        save()
    }

    private func milliseconds(_ time: CMTime) -> Int64? {
        time.isNumeric ? Int64((time.seconds * 1000).rounded()) : nil
    }

    private func asset(_ url: URL) -> AVURLAsset {
        AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true])
    }
}
