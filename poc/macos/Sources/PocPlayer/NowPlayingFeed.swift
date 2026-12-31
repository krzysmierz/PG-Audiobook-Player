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
        let next = engine.nowPlaying
        if let next, let now, next.continues(now) { return }
        guard next != now else { return }
        now = next
        do {
            if let next {
                try JSONEncoder().encode(next).write(to: AppData.nowPlaying, options: .atomic)
            } else {
                try FileManager.default.removeItem(at: AppData.nowPlaying)
            }
        } catch {
            // The widget is an extra, so playback goes on without it.
            NSLog("Widżet nie dostał stanu: \(error.localizedDescription)")
        }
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
