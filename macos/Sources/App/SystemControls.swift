import AppKit
import Domain
import Media
import MediaPlayer
import Observation

/// Media keys, headphones and the system player. They control the same book as the window.
@MainActor final class SystemControls {
    private let model: AppModel
    private let center = MPNowPlayingInfoCenter.default()
    private var artwork: (hash: String, picture: MPMediaItemArtwork)?
    private var player: BookPlayer { model.player }

    init(_ model: AppModel) {
        self.model = model
        let commands = MPRemoteCommandCenter.shared()
        on(commands.playCommand) { $0.play() }
        on(commands.pauseCommand) { $0.player.pause() }
        on(commands.togglePlayPauseCommand) { $0.player.state.isPlaying ? $0.player.pause() : $0.play() }
        on(commands.skipBackwardCommand) { $0.player.skipBack() }
        on(commands.skipForwardCommand) { $0.player.skipForward() }
        on(commands.previousTrackCommand) { $0.player.previousChapter() }
        on(commands.nextTrackCommand) { $0.player.nextChapter() }
        commands.changePlaybackPositionCommand.addTarget { [weak self] event in
            let seconds = (event as? MPChangePlaybackPositionCommandEvent)?.positionTime
            return MainActor.assumeIsolated { self?.jump(toSeconds: seconds) ?? .commandFailed }
        }
        observe()
    }

    private func on(_ command: MPRemoteCommand, _ action: @escaping @MainActor (AppModel) -> Void) {
        command.addTarget { [weak model] _ in
            MainActor.assumeIsolated {
                guard let model, model.player.state.book != nil else { return .noActionableNowPlayingItem }
                action(model)
                return .success
            }
        }
    }

    /// The system shows one chapter, so a slip on its short slider cannot lose the place in the book.
    private func jump(toSeconds seconds: Double?) -> MPRemoteCommandHandlerStatus {
        guard let seconds, let book = player.state.book else { return .commandFailed }
        let part = BookPart(book, player.durationsMs, player.place)
        let ms = Int64(seconds * 1000)
        player.jump(to: ms <= 0 ? part.from : skipTarget(player.durationsMs, from: part.from, byMs: ms) ?? part.from)
        return .success
    }

    private func observe() {
        withObservationTracking {
            publish()
        } onChange: { [weak self] in
            Task { @MainActor in self?.observe() }
        }
    }

    private func publish() {
        let state = player.state
        let commands = MPRemoteCommandCenter.shared()
        commands.skipBackwardCommand.preferredIntervals = [NSNumber(value: model.settings.skipBackMs / 1000)]
        commands.skipForwardCommand.preferredIntervals = [NSNumber(value: model.settings.skipForwardMs / 1000)]
        guard let book = state.book else {
            center.nowPlayingInfo = nil
            center.playbackState = .stopped
            return
        }
        let (durations, place) = (player.durationsMs, player.place)
        let part = BookPart(book, durations, place)
        let rate = Double(state.listening?.ratePercent ?? 100) / 100
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: book.title, MPMediaItemPropertyArtist: state.chapter.map { book.chapters[$0].title } ?? book.author ?? "",
            MPNowPlayingInfoPropertyMediaType: MPNowPlayingInfoMediaType.audio.rawValue,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: Double(distanceMs(part.from, place, durations) ?? 0) / 1000,
            MPNowPlayingInfoPropertyPlaybackRate: state.isPlaying ? rate : 0, MPNowPlayingInfoPropertyDefaultPlaybackRate: rate,
        ]
        if let length = part.lengthMs { info[MPMediaItemPropertyPlaybackDuration] = Double(length) / 1000 }
        if let artwork, artwork.hash == book.coverHash { info[MPMediaItemPropertyArtwork] = artwork.picture } else { loadArtwork(book) }
        center.nowPlayingInfo = info
        center.playbackState = state.isPlaying ? .playing : .paused
    }

    private func loadArtwork(_ book: Book) {
        artwork = nil
        guard let hash = book.coverHash else { return }
        Task {
            guard let image = await model.cover(hash, side: 600), player.state.book?.coverHash == hash, artwork?.hash != hash else { return }
            artwork = (hash, makeArtwork(image))
            publish()
        }
    }
}

/// The system asks for the picture on a queue of its own.
private nonisolated func makeArtwork(_ image: NSImage) -> MPMediaItemArtwork {
    MPMediaItemArtwork(boundsSize: image.size) { _ in image }
}
