import AVFoundation
import Domain
import Foundation
import Observation
import os

/// With a check every second of the book at most 5 s may be lost in a crash.
private let saveEveryMs: Int64 = 4_000
/// Enough to start the next file without a gap, and a book can have hundreds.
private let preparedFiles = 3

/// Keeps the listening on disk. The player goes on without waiting, so a failed save is up to the store to repeat.
@MainActor public protocol ListeningStore: AnyObject {
    var installation: String { get }
    func save(_ book: Book, _ listening: Listening, _ history: [HistoryEntry], isPlaying: Bool)
}

public struct PlayerState: Equatable, Sendable {
    public var book: Book?
    /// The place in it is the last saved one. `BookPlayer.place` tells the current one.
    public var listening: Listening?
    public var isPlaying = false
    /// Nil before the first chapter.
    public var chapter: Int?
    /// After a big jump, until the user listens there for 30 s or accepts the progress (D-07).
    public var needsConfirmation = false
    /// The end came after a big jump, so only the user can tell whether the book is finished.
    public var asksToFinish = false
    /// Index of the file that cannot be played.
    public var brokenTrack: Int?
}

/// Applies the shared rules of a book for every caller: the window and the media keys.
@MainActor @Observable public final class BookPlayer: SyncedPlayer {
    public private(set) var state = PlayerState()
    @ObservationIgnored public var settings = PlaybackSettings()
    /// After every change that the other device should know.
    @ObservationIgnored public var onChange: (PlayerChange) -> Void = { _ in }

    private struct Queued {
        let track: Int
        let item: AVPlayerItem
        let endMs: Int64?
        let status: NSKeyValueObservation
    }

    /// Jumps add up also when the user comes back from another book. Only this process remembers them.
    private struct Left {
        let tracks: [Int64]
        let listening: Listening
        let progress: Domain.Progress
    }

    @ObservationIgnored private let player = AVQueuePlayer()
    @ObservationIgnored private let store: any ListeningStore
    @ObservationIgnored private let now: () -> Int64
    /// The file being played and the next ones.
    @ObservationIgnored private var queue: [Queued] = []
    /// The place while the book does not play or a seek is on its way, and the last known one otherwise.
    @ObservationIgnored private var position = TrackPosition.start
    @ObservationIgnored private var progress = Domain.Progress(furthest: .start, anchor: .start)
    /// The number of the seek that has not ended yet.
    @ObservationIgnored private var pendingSeek: Int?
    @ObservationIgnored private var seeks = 0
    @ObservationIgnored private var hasReachedEnd = false
    /// The end of a pause, or its start while the book does not play.
    @ObservationIgnored private var pausedAtMs: Int64 = 0
    @ObservationIgnored private var saved = TrackPosition.start
    @ObservationIgnored private var left: [Int64: Left] = [:]
    @ObservationIgnored private var timeObserver: Any?
    @ObservationIgnored private var itemObserver: NSKeyValueObservation?
    /// Keeps the Mac awake, but not its display.
    @ObservationIgnored private var activity: (any NSObjectProtocol)?

    public init(store: any ListeningStore, isMuted: Bool = false, now: @escaping () -> Int64 = { Date.now.ms }) {
        self.store = store
        self.now = now
        player.isMuted = isMuted
        timeObserver = player.addPeriodicTimeObserver(forInterval: CMTime(value: 1, timescale: 1), queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.follow() }
        }
        // The time observer goes silent once the queue runs out, so the end is only visible here.
        itemObserver = player.observe(\.currentItem) { [weak self] _, _ in Task { @MainActor in self?.follow() } }
    }

    isolated deinit {
        if let timeObserver { player.removeTimeObserver(timeObserver) }
        if let activity { ProcessInfo.processInfo.endActivity(activity) }
    }

    /// Not observed, because it changes all the time.
    public var place: TrackPosition {
        guard state.isPlaying, pendingSeek == nil, let current, let time = current.item.currentTime().ms else { return position }
        // The clock of the player can pass the end by a millisecond.
        return TrackPosition(track: current.track, offsetMs: min(max(0, time), endMs(current.track) ?? .max))
    }

    /// The file being played tells its length before the import has read it.
    public var durationsMs: [Int64?] {
        var known = state.book?.durationsMs ?? []
        for queued in queue where known[queued.track] == nil && queued.item.status == .readyToPlay {
            known[queued.track] = queued.item.duration.ms
        }
        return known
    }

    private var current: Queued? { player.currentItem.flatMap { item in queue.first { $0.item === item } } }
    private var rate: Int { state.listening?.ratePercent ?? 100 }

    private var isAtEnd: Bool {
        let durations = durationsMs
        guard place.track == durations.count - 1 else { return false }
        return hasReachedEnd || (durations[place.track].map { place.offsetMs >= $0 - 1 } ?? false)
    }

    // MARK: Opening

    /// Opens the book at its saved place, paused. The same book only takes over what the import has learned since.
    public func open(_ book: Book) {
        if let current = state.book, current.id == book.id { return update(current, book) }
        pause()
        capture()
        leave()
        load(book, book.listening)
    }

    private func leave() {
        guard let book = state.book, let listening = state.listening else { return }
        left[book.id] = Left(tracks: book.tracks.map(\.id), listening: listening, progress: progress)
    }

    /// Another library takes over, so nothing of the open book may be saved any more.
    public func close() {
        setPlaying(false)
        state = PlayerState()
        left = [:]
        clearQueue()
    }

    private func update(_ old: Book, _ new: Book) {
        if old.tracks.map(\.id) == new.tracks.map(\.id), old.tracks.map(\.url) == new.tracks.map(\.url) {
            state.book = new
            state.listening?.fit(new.durationsMs)
            progress.fit(new.durationsMs)
            position = position.fitted(to: new.durationsMs)
            refreshEnds()
            return showChapter()
        }
        capture()
        guard let listening = state.listening else { return }
        let wasPlaying = state.isPlaying
        setPlaying(false)
        leave()
        load(new, listening.moved(from: old.tracks, to: new.tracks) ?? new.listening)
        if wasPlaying { play() }
    }

    private func load(_ book: Book, _ listening: Listening) {
        var listening = listening
        listening.fit(book.durationsMs)
        clearQueue()
        state = PlayerState(book: book, listening: listening)
        hasReachedEnd = false
        pausedAtMs = listening.pausedAtMs
        position = listening.place
        saved = position
        let same = left.removeValue(forKey: book.id).flatMap {
            $0.tracks == book.tracks.map(\.id) && $0.listening.place == listening.place && $0.listening.furthest == listening.furthest ? $0 : nil
        }
        progress = same?.progress ?? Domain.Progress.restored(furthest: listening.furthest, place: position, durationsMs: book.durationsMs)
        progress.resume(at: position)
        state.needsConfirmation = progress.needsConfirmation
        showChapter()
        move(to: position)
        onChange(.opened)
    }

    // MARK: Playing

    public func play() {
        guard state.book != nil, !state.isPlaying else { return }
        if isAtEnd {
            // A finished book starts over only when the user says so in the app.
            if progress.needsConfirmation { state.asksToFinish = true }
            return
        }
        state.brokenTrack = nil
        rewindAfterPause()
        progress.resume(at: position)
        setPlaying(true)
        if pendingSeek == nil {
            if let current, current.track == position.track, current.item.status != .failed, current.endMs == endMs(current.track) {
                player.rate = Float(rate) / 100
            } else {
                // An item that failed to open never recovers, even when its file is back.
                move(to: position)
            }
        }
        capture()
        onChange(.started)
    }

    public func pause() {
        guard state.isPlaying else { return }
        stop(at: place)
    }

    public func togglePlay() { if state.isPlaying { pause() } else { play() } }

    private func stop(at place: TrackPosition) {
        position = place
        pausedAtMs = now()
        progress.listen(to: place, durationsMs)
        setPlaying(false)
        capture()
        showChapter()
        onChange(.paused)
    }

    private func setPlaying(_ isPlaying: Bool) {
        if !isPlaying { player.pause() }
        guard isPlaying != state.isPlaying else { return }
        state.isPlaying = isPlaying
        if isPlaying {
            activity = ProcessInfo.processInfo.beginActivity(options: .userInitiated, reason: "Audiobook")
        } else if let ended = activity {
            ProcessInfo.processInfo.endActivity(ended)
            activity = nil
        }
    }

    private func rewindAfterPause() {
        guard let book = state.book else { return }
        let durations = durationsMs
        let starts = book.embeddedChapters.isEmpty ? [] : book.chapterStarts.compactMap { globalPosition(durations, $0) }
        let interruption = state.listening?.interruption.flatMap { globalPosition(durations, $0) }
        let resumed = resumeInBook(
            durations, at: position, interruptionMs: interruption, pauseMs: max(0, now() - pausedAtMs), chapterStartsMs: starts,
            rule: settings.rewind)
        guard let resumed else { return }
        state.listening?.interruption = resumed.interruptionMs.flatMap { trackPosition(durations, $0) }
        pausedAtMs = now()
        if resumed.positionMs != globalPosition(durations, position), let target = trackPosition(durations, resumed.positionMs) { move(to: target) }
    }

    // MARK: Queue

    private func clearQueue() {
        player.pause()
        pendingSeek = nil
        queue = []
        player.removeAllItems()
    }

    private func endMs(_ track: Int) -> Int64? { state.book?.tracks[track].durationMs }

    /// Seeks there, or reports that the file is missing. The sound comes back once the seek ends.
    private func move(to target: TrackPosition) {
        position = target
        let isReady = current.map { $0.track == target.track && $0.item.status != .failed && $0.endMs == endMs($0.track) } ?? false
        if !isReady {
            clearQueue()
            fillQueue(from: target.track)
        }
        guard let item = current?.item else { return fail(target.track) }
        seeks += 1
        let number = seeks
        pendingSeek = number
        let time = CMTime(value: target.offsetMs, timescale: 1000)
        item.seek(to: time, toleranceBefore: .zero, toleranceAfter: .zero) { [weak self] _ in
            Task { @MainActor in self?.arrive(number) }
        }
    }

    private func arrive(_ number: Int) {
        guard number == pendingSeek else { return }
        pendingSeek = nil
        if state.isPlaying { player.rate = Float(rate) / 100 }
        follow()
    }

    private func fillQueue(from track: Int) {
        guard let book = state.book else { return }
        queue.removeAll { $0.track < track }
        while queue.count < preparedFiles {
            let next = queue.last.map { $0.track + 1 } ?? track
            guard book.tracks.indices.contains(next), let url = book.tracks[next].url else { return }
            let item = AVPlayerItem(asset: AVURLAsset(url: url, options: [AVURLAssetPreferPreciseDurationAndTimingKey: true]))
            item.audioTimePitchAlgorithm = .timeDomain
            // AVFoundation trusts the header of a cut MP3 and would play silence up to the declared end.
            if let end = endMs(next) { item.forwardPlaybackEndTime = CMTime(value: end, timescale: 1000) }
            let status = item.observe(\.status) { [weak self] _, _ in Task { @MainActor in self?.follow() } }
            queue.append(Queued(track: next, item: item, endMs: endMs(next), status: status))
            player.insert(item, after: nil)
        }
    }

    /// The import has learned new lengths. AVFoundation can stall when the end changes in the file being played, so `follow`
    /// watches that one.
    private func refreshEnds() {
        guard let current, queue.contains(where: { $0.track > current.track && $0.endMs != endMs($0.track) }) else { return }
        for queued in queue where queued.track > current.track { player.remove(queued.item) }
        queue.removeAll { $0.track > current.track }
        fillQueue(from: current.track)
    }

    /// Reads the position, prepares the next files and notices an unreadable file and the end of the book.
    private func follow() {
        guard let book = state.book, !queue.isEmpty else { return }
        let reached = current?.track ?? queue[queue.count - 1].track + 1
        // The queue silently jumps over files it cannot read.
        if let failed = queue.first(where: { (position.track...max(position.track, reached)).contains($0.track) && $0.item.status == .failed }) {
            Logger.player.error("A file cannot be played: \(String(describing: failed.item.error))")
            return fail(failed.track)
        }
        guard state.isPlaying, pendingSeek == nil else { return }
        guard let current else { return reached < book.tracks.count ? fail(reached) : reachEnd() }
        let isNextFile = current.track != position.track
        position = place
        progress.listen(to: position, durationsMs)
        if let end = endMs(current.track), end != current.endMs, position.offsetMs >= end {
            if current.track == book.tracks.count - 1 { return reachEnd() }
            move(to: TrackPosition(track: current.track + 1, offsetMs: 0))
            capture()
            return showChapter()
        }
        if isNextFile { fillQueue(from: current.track) }
        let isNextChapter = book.chapterIndex(at: position) != state.chapter
        if isNextFile || isNextChapter || position.offsetMs - saved.offsetMs >= saveEveryMs { capture() }
        showChapter()
    }

    private func fail(_ track: Int) {
        pendingSeek = nil
        state.brokenTrack = track
        let place = track == position.track ? position : TrackPosition(track: track, offsetMs: 0)
        if state.isPlaying { stop(at: place) }
        clearQueue()
    }

    /// AVFoundation goes on from its buffer after the disk is gone, and the place would move on without the sound.
    public func lose(volume: URL) {
        guard let url = state.book?.tracks[position.track].url, url.isInside(volume) else { return }
        position = place
        fail(position.track)
    }

    private func reachEnd() {
        let durations = durationsMs
        hasReachedEnd = true
        stop(at: TrackPosition(track: durations.count - 1, offsetMs: durations.last.flatMap { $0 } ?? position.offsetMs))
        if progress.needsConfirmation { state.asksToFinish = true } else { finish() }
    }

    // MARK: Moving

    /// The answer of the user to a request for a new place, also in another file.
    public func jump(to target: TrackPosition) {
        guard let listening = state.listening, state.book?.tracks.indices.contains(target.track) == true else { return }
        let (from, durations) = (place, durationsMs)
        if state.isPlaying { progress.listen(to: from, durations) }
        progress.jump(to: target, durations)
        // The pause counts from the chosen place, so resuming never rewinds away from it.
        pausedAtMs = now()
        hasReachedEnd = false
        state.listening?.interruption = nil
        state.asksToFinish = false
        state.brokenTrack = nil
        position = target
        // AVFoundation would wait at the very end instead of leaving the file.
        let isOver = state.isPlaying && durations[target.track] == target.offsetMs && target.track == durations.count - 1
        if isOver { clearQueue() } else { move(to: target) }
        let isWorthKeeping = isSignificantMove(from: from, to: target, durations)
        capture(isWorthKeeping ? [HistoryEntry(cycle: listening.cycle, place: from, furthest: progress.furthest, atMs: now())] : [])
        showChapter()
        onChange(.moved)
        if isOver { reachEnd() }
    }

    public func skip(byMs delta: Int64) { if let target = skipTarget(durationsMs, from: place, byMs: delta) { jump(to: target) } }
    public func skipBack() { skip(byMs: -settings.skipBackMs) }
    public func skipForward() { skip(byMs: settings.skipForwardMs) }

    public func previousChapter() {
        guard let book = state.book else { return }
        jump(to: Domain.previousChapter(book.chapterStarts, place, durationsMs))
    }

    public var nextChapterStart: TrackPosition? { state.book.flatMap { Domain.nextChapter($0.chapterStarts, place) } }
    public func nextChapter() { if let next = nextChapterStart { jump(to: next) } }

    // MARK: Decisions of the user

    public func setRate(_ percent: Int) {
        guard state.listening != nil else { return }
        capture()
        change { $0.setRate(percent, by: store.installation) }
        if state.isPlaying, pendingSeek == nil { player.rate = Float(percent) / 100 }
        onChange(.rate)
    }

    public func acceptProgress() {
        progress.accept(place)
        state.asksToFinish = false
        capture()
        onChange(.moved)
    }

    public func finish() {
        capture()
        state.asksToFinish = false
        change { $0.finish(by: store.installation, nowMs: now()) }
        onChange(.moved)
    }

    public func unfinish() {
        capture()
        change { $0.unfinish(by: store.installation) }
        onChange(.moved)
    }

    /// Opens a new cycle at the beginning. The previous one stays in the history.
    public func startOver() {
        pause()
        capture()
        guard let book = state.book, let old = state.listening else { return }
        var next = old
        next.startCycle(UUID().uuidString, by: store.installation, nowMs: now())
        state = PlayerState(book: book, listening: next)
        progress = Domain.Progress(furthest: .start, anchor: .start)
        pausedAtMs = now()
        hasReachedEnd = false
        saved = .start
        move(to: .start)
        showChapter()
        store.save(book, next, [old.history(nowMs: now())], isPlaying: false)
        onChange(.moved)
    }

    public func skipBrokenTrack() {
        guard let broken = state.brokenTrack, let book = state.book, broken + 1 < book.tracks.count else { return }
        jump(to: TrackPosition(track: broken + 1, offsetMs: 0))
        play()
    }

    private func change(_ edit: (inout Listening) -> Void) {
        guard let book = state.book, let old = state.listening else { return }
        var next = old
        edit(&next)
        if next == old { return }
        state.listening = next
        store.save(book, next, [], isPlaying: state.isPlaying)
    }

    // MARK: Saving

    public func saveNow() { capture() }

    private func capture(_ history: [HistoryEntry] = []) {
        guard let book = state.book, let old = state.listening else { return }
        let at = place
        if state.isPlaying { progress.listen(to: at, durationsMs) }
        var next = old
        next.move(
            to: at, furthest: progress.furthest, interruption: old.interruption.flatMap { at < $0 ? $0 : nil },
            pausedAtMs: state.isPlaying ? now() : pausedAtMs, by: store.installation)
        saved = at
        if state.needsConfirmation != progress.needsConfirmation { state.needsConfirmation = progress.needsConfirmation }
        if next == old, history.isEmpty { return }
        state.listening = next
        store.save(book, next, history, isPlaying: state.isPlaying)
        if state.isPlaying { onChange(.progress) }
    }

    // MARK: The other device

    public var openBook: Book? { state.book }
    public var openListening: Listening? { state.listening }
    public var isPlaying: Bool { state.isPlaying }

    @discardableResult public func take(_ listening: Listening) -> () -> Void {
        guard let book = state.book, let old = state.listening else { return {} }
        let oldProgress = progress
        state.listening = listening
        if listening.place == old.place, listening.cycle == old.cycle {
            progress.reach(listening.furthest)
            if !state.isPlaying { pausedAtMs = listening.pausedAtMs }
        } else {
            setPlaying(false)
            progress = Domain.Progress.restored(furthest: listening.furthest, place: listening.place, durationsMs: book.durationsMs)
            pausedAtMs = listening.pausedAtMs
            hasReachedEnd = false
            state.asksToFinish = false
            state.brokenTrack = nil
            saved = listening.place
            move(to: listening.place)
            showChapter()
        }
        if state.needsConfirmation != progress.needsConfirmation { state.needsConfirmation = progress.needsConfirmation }
        if state.isPlaying, pendingSeek == nil, listening.ratePercent != old.ratePercent { player.rate = Float(listening.ratePercent) / 100 }
        return { [self] in
            take(old)
            progress = oldProgress
            state.needsConfirmation = progress.needsConfirmation
        }
    }

    /// **Cofnij** to a place from the history. The current one takes its position there.
    public func undo(_ entry: HistoryEntry, finishedAtMs: Int64?, cycleFurthest: TrackPosition?) {
        let wasPlaying = state.isPlaying
        pause()
        capture()
        guard let book = state.book, let old = state.listening else { return }
        var next = old
        next.undo(entry, finishedAtMs: finishedAtMs, cycleFurthest: cycleFurthest, by: store.installation, nowMs: now())
        take(next)
        store.save(book, next, old.isUntouched ? [] : [old.history(nowMs: now())], isPlaying: false)
        onChange(.moved)
        if wasPlaying { play() }
    }

    private func showChapter() {
        let chapter = state.book?.chapterIndex(at: place)
        if chapter != state.chapter { state.chapter = chapter }
    }
}

extension URL {
    public func isInside(_ folder: URL) -> Bool { pathComponents.starts(with: folder.pathComponents) }
}

extension Logger {
    static let player = Logger(subsystem: "pg.audiobook.player", category: "player")
}
