import Domain
import Foundation
import Library

/// A player without sound. Every command moves the place at once.
@MainActor final class ProbePlayer: SyncedPlayer {
    private(set) var openBook: Book?
    private(set) var openListening: Listening?
    private(set) var isPlaying = false
    var onChange: (PlayerChange) -> Void = { _ in }
    private let library: Library
    private var lastSave: Task<Void, any Error>?

    init(_ library: Library) { self.library = library }

    func open(_ book: Book?) {
        isPlaying = false
        (openBook, openListening) = (book, book?.listening)
        onChange(.opened)
    }

    func saveNow() {}

    func take(_ listening: Listening) -> () -> Void {
        let old = openListening
        openListening = listening
        return { self.openListening = old }
    }

    func play() {
        isPlaying = true
        onChange(.started)
    }

    func pause() {
        isPlaying = false
        onChange(.paused)
    }

    func seek(to place: TrackPosition) {
        edit(remembers: true) { $0.move(to: place, furthest: $0.furthest, interruption: nil, pausedAtMs: Date.now.ms, by: $1) }
        onChange(.moved)
    }

    func listen(_ ms: Int64) {
        edit {
            let place = TrackPosition(track: $0.place.track, offsetMs: $0.place.offsetMs + ms)
            $0.move(to: place, furthest: max($0.furthest, place), interruption: nil, pausedAtMs: Date.now.ms, by: $1)
        }
        onChange(isPlaying ? .progress : .paused)
    }

    func edit(remembers: Bool = false, _ change: (inout Listening, String) -> Void) {
        guard let book = openBook, let old = openListening else { return }
        var next = old
        change(&next, library.installation)
        openListening = next
        lastSave = library.save(book, next, remembers && !old.isUntouched ? [old.history(nowMs: Date.now.ms)] : [], isPlaying: isPlaying)
    }

    func saved() async { _ = await lastSave?.result }
}
