package pg.audiobook.domain

enum class PlayerChange {
    PROGRESS, STARTED, PAUSED, MOVED, OPENED, RECOGNIZED, RATE,

    /** The audio output changed or a call has started. */
    DISTURBED,
}

/** What synchronization needs from a player. Playback itself never waits for it. Main thread only. */
interface SyncedPlayer {
    /** Only what the disk already holds. */
    val library: Library

    /** Fingerprint of the open copy. Null while its files are hashed. */
    val openBook: String?

    /** A book is open, but its fingerprint is not known yet. It can be any book of the library. */
    val isRecognizing: Boolean
    val openRecord: BookRecord?
    val durations: List<Long?>

    /** Also while the player waits for data. */
    val isActive: Boolean
    var onChange: (PlayerChange) -> Unit

    /** Saves the current place. `false` when the disk refuses. */
    fun capture(): Boolean

    /** Saves all changes at once and moves the open book to its new place without starting it. `false` changes nothing. */
    fun commit(change: (Library) -> Library): Boolean
    fun pauseForSync()

    /** Tells whether the position really grows, which proves that there is sound. */
    fun checkAdvancing(answer: (Boolean) -> Unit)

    /** Asked when the user presses play. `true` means that the start waits for the other device. */
    var onPlayRequest: () -> Boolean

    /** Starts from the own place like the play button, but without asking [onPlayRequest]. */
    fun startListening()

    // Start after a transfer

    /** The system lets this app start sound only after the user touches its notification. */
    val needsTap: Boolean

    /** Another app has taken the sound over since this player paused. */
    val hasOtherSound: Boolean

    /** Keeps the device awake for a moment and tells what prevents sound at this place of the open book. */
    fun checkReadiness(place: TrackPosition, answer: (SyncRefusal?) -> Unit)

    /** Plays from another place without saving it. [grows] comes once the position really advances. */
    fun begin(place: TrackPosition, ratePercent: Int, grows: () -> Unit)

    /** Saves the change and goes on playing. `false` changes nothing, and [stopBegun] has to follow. */
    fun keepBegun(change: (Library) -> Library): Boolean

    /** Silence, back at the own place. */
    fun stopBegun()
}
