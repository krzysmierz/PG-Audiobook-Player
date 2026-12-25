package pg.audiobook.poc

import android.util.AtomicFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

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
)

class StateStore(file: File) {
    private val file = AtomicFile(file)

    private var unreadable = false

    /** Throws [IOException] for a damaged state too. The next [save] then keeps the original under another name. */
    fun load(): SavedState? {
        if (!file.baseFile.exists()) return null
        return try {
            Json.decodeFromString<SavedState>(file.readFully().decodeToString()).also {
                require(it.track in it.tracks.indices && it.offsetMs >= 0 && it.rate > 0)
                require(it.tracks.all { track -> track.durationMs == null || track.durationMs >= 0 })
            }
        } catch (e: Exception) {
            unreadable = true
            throw IOException("Saved state is unreadable", e)
        }
    }

    fun save(state: SavedState) {
        setAsideUnreadableState()
        val stream = file.startWrite()
        try {
            stream.write(Json.encodeToString(state).encodeToByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    private fun setAsideUnreadableState() {
        if (!unreadable) return
        val original = file.baseFile
        if (original.exists()) {
            val name = "${original.name}.uszkodzony-${System.currentTimeMillis()}"
            Files.move(original.toPath(), original.resolveSibling(name).toPath())
        }
        unreadable = false
    }
}
