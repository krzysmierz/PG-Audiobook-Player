public enum PlayerChange: Sendable { case progress, started, paused, moved, opened, recognized, rate }

/// What synchronization needs from a player. Playback itself never waits for it.
@MainActor public protocol SyncedPlayer: AnyObject {
    /// Only what the disk already holds.
    var library: Library { get }
    /// Fingerprint of the open copy. Nil while its files are hashed.
    var openBook: String? { get }
    /// A book is open, but its fingerprint is not known yet. It can be any book of the library.
    var isRecognizing: Bool { get }
    var openRecord: BookRecord? { get }
    var durationsMs: [Int64?] { get }
    var isPlaying: Bool { get }
    var onChange: ((PlayerChange) -> Void)? { get set }

    /// Saves the current place. False when the disk refuses.
    func capture() -> Bool
    /// Saves all changes at once and moves the open book to its new place without starting it. False changes nothing.
    func commit(_ change: (inout Library) -> Void) -> Bool
    func pause()
}
