public enum PlayerChange: Sendable {
    case progress, started, paused, moved, opened, recognized, rate
    /// The audio output changed or the Mac is going to sleep.
    case disturbed
}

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

    /// Asked when the user presses play. True means that the start waits for the other device.
    var onPlayRequest: (() -> Bool)? { get set }
    /// Starts from the own place like the play button, but without asking `onPlayRequest`.
    func startListening()

    // MARK: Start after a transfer

    /// Wakes the device and tells what prevents sound at this place of the open book.
    func checkReadiness(at place: TrackPosition, _ answer: @escaping @MainActor (SyncRefusal?) -> Void)
    /// Plays from another place without saving it. `grows` comes once the position really advances.
    func begin(at place: TrackPosition, ratePercent: Int, grows: @escaping @MainActor () -> Void)
    /// Saves the change and goes on playing. False changes nothing, and `stopBegun` has to follow.
    func keepBegun(_ change: (inout Library) -> Void) -> Bool
    /// Silence, back at the own place.
    func stopBegun()
}
