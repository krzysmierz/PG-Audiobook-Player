import Domain
import Foundation
import Media
import NowPlaying
import Observation
import WidgetKit

/// Tells the widget and the mini player what plays, only when it changes.
@MainActor @Observable final class NowPlayingFeed {
    private(set) var now: NowPlaying?
    @ObservationIgnored private let engine: PlayerEngine
    @ObservationIgnored private var isStarted = false
    /// What the widget can read. Unknown at first, and older than `now` after a failed write.
    @ObservationIgnored private var written: NowPlaying??

    init(engine: PlayerEngine) { self.engine = engine }

    func start() {
        guard !isStarted else { return }
        isStarted = true
        observe()
    }

    /// `position` is left out on purpose, because it changes four times a second. Every save changes `openRecord`.
    private func observe() {
        withObservationTracking {
            _ = (engine.isPlaying, engine.rate, engine.files, engine.durationsMs, engine.openRecord)
        } onChange: { [weak self] in
            Task { @MainActor in self?.observe() }
        }
        publish()
    }

    func publish() {
        // Before the start the saved book is still being read, so an empty player means nothing.
        guard isStarted else { return }
        let next = engine.nowPlaying
        let continues = if let next, let now { next.continues(now) } else { next == now }
        if !continues { now = next }
        guard written != .some(now) else { return }
        do {
            if let now {
                try JSONEncoder().encode(now).write(to: AppData.nowPlaying, options: .atomic)
            } else if FileManager.default.fileExists(atPath: AppData.nowPlaying.path) {
                try FileManager.default.removeItem(at: AppData.nowPlaying)
            }
        } catch {
            // The widget is an extra, so playback goes on without it. The next save tries again.
            NSLog("Widżet nie dostał stanu: \(error.localizedDescription)")
            return
        }
        written = .some(now)
        WidgetCenter.shared.reloadTimelines(ofKind: AppData.widgetKind)
    }
}

extension PlayerEngine {
    fileprivate var nowPlaying: NowPlaying? {
        guard files.indices.contains(position.track) else { return nil }
        return NowPlaying(
            title: files[position.track].deletingLastPathComponent().lastPathComponent, track: position.track,
            trackCount: files.count, positionMs: globalMs, durationMs: bookEnd(durationsMs: durationsMs),
            ratePercent: Int((rate * 100).rounded()), isPlaying: isPlaying, at: .now)
    }
}
