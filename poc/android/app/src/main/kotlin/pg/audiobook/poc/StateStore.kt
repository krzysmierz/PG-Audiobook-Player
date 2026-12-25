package pg.audiobook.poc

import android.util.AtomicFile
import java.io.File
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

    fun load(): SavedState? =
        if (file.baseFile.exists()) Json.decodeFromString(file.readFully().decodeToString()) else null

    fun save(state: SavedState) {
        val stream = file.startWrite()
        try {
            stream.write(Json.encodeToString(state).encodeToByteArray())
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }
}
