package pg.audiobook.poc

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import pg.audiobook.domain.BookRecord
import pg.audiobook.domain.Library
import java.util.UUID

@Serializable
data class SavedTrack(val uri: String, val title: String, val durationMs: Long?)

@Serializable
data class SavedState(
    val tracks: List<SavedTrack>,
    val track: Int,
    val offsetMs: Long,
    val rate: Float,
    val interruptionMs: Long?,
    val pausedAt: Long,
    /** Missing in files written before synchronization existed. */
    val library: Library? = null,
    val openBook: String? = null,
    val record: BookRecord? = null,
    val digests: List<FileDigest>? = null,
    val stamp: String? = null,
    val hasChosenPlace: Boolean = false,
    val hasChosenRate: Boolean = false,
)

class StateStore(private val file: File) {
    private val newFile = file.resolveSibling("${file.name}.new")

    /** Written to the state and beside it on the first save. A restored older state no longer matches the second file. */
    private val stampFile = file.resolveSibling("${file.name}.stamp")
    private val stamp by lazy { UUID.randomUUID().toString().also(stampFile::writeText) }

    private var unreadable = false

    /** Throws [IOException] for a damaged state too. The next [save] then keeps the original under another name. */
    fun load(): SavedState? {
        if (!file.exists()) return null
        return try {
            Json.decodeFromString<SavedState>(file.readText()).also {
                require((it.track in it.tracks.indices || it.tracks.isEmpty()) && it.offsetMs >= 0 && it.rate > 0)
                require(it.tracks.all { track -> track.durationMs == null || track.durationMs >= 0 })
            }.let {
                val isOlderCopy = it.library != null && it.stamp != stampFile.takeIf(File::exists)?.readText()
                if (isOlderCopy) it.copy(library = it.library.asNewInstallation(), record = it.record?.copy(spent = 0)) else it
            }
        } catch (e: Exception) {
            unreadable = true
            throw IOException("Saved state is unreadable", e)
        }
    }

    /** `AtomicFile` only logs a failed sync or rename, and the Mac must not get an answer about a place that was not saved. */
    fun save(state: SavedState) {
        setAsideUnreadableState()
        val content = Json.encodeToString(state.copy(stamp = stamp)).encodeToByteArray()
        FileOutputStream(newFile).use {
            it.write(content)
            it.fd.sync()
        }
        Files.move(newFile.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    private fun setAsideUnreadableState() {
        if (!unreadable) return
        if (file.exists()) {
            val name = "${file.name}.uszkodzony-${System.currentTimeMillis()}"
            Files.move(file.toPath(), file.resolveSibling(name).toPath())
        }
        unreadable = false
    }
}
