package pg.audiobook.domain

enum class PlayerChange { PROGRESS, STARTED, PAUSED, MOVED, OPENED, RECOGNIZED, RATE }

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
}
