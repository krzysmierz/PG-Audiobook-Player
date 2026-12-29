package pg.audiobook.poc

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract.Document
import kotlinx.serialization.Serializable
import pg.audiobook.domain.SyncRefusal
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Lets a restart skip hashing files that have not changed. */
@Serializable
data class FileDigest(val size: Long, val modifiedMs: Long, val hash: String)

/** Hashes whole files, so it runs in the background. */
class CopyReader(private val context: Context) {
    /** Null when any file cannot be read. */
    fun digest(uris: List<String>, known: List<FileDigest>): List<FileDigest>? = try {
        uris.mapIndexed { index, uri -> digest(Uri.parse(uri), known.getOrNull(index)) }
    } catch (e: Exception) {
        if (e.isUnreadable()) null else throw e
    }

    /** A missing file does not make another copy, a changed one does. */
    fun hasNoOtherFiles(uris: List<String>, known: List<FileDigest>): Boolean =
        uris.size == known.size && uris.zip(known).all { (uri, digest) ->
            try {
                digest(Uri.parse(uri), digest).hash == digest.hash
            } catch (e: Exception) {
                e.isUnreadable() || throw e
            }
        }

    /** Whether this one file is still the same. */
    fun refusal(uri: String, known: FileDigest): SyncRefusal? = try {
        SyncRefusal.COPY_DIFFERS.takeIf { digest(Uri.parse(uri), known).hash != known.hash }
    } catch (e: Exception) {
        if (e.isUnreadable()) SyncRefusal.FILE_UNAVAILABLE else throw e
    }

    /** The last one means that the document no longer exists. */
    private fun Exception.isUnreadable() = this is IOException || this is SecurityException || this is IllegalArgumentException

    /** Some sources give no time, so only the content tells whether such a file has changed. */
    @OptIn(ExperimentalStdlibApi::class)
    private fun digest(uri: Uri, known: FileDigest?): FileDigest {
        val (size, modifiedMs) = sizeAndTime(uri)
        return known?.takeIf { it.size == size && it.modifiedMs == modifiedMs && modifiedMs > 0 }
            ?: FileDigest(size, modifiedMs, hash(uri).toHexString())
    }

    private fun sizeAndTime(uri: Uri): Pair<Long, Long> {
        if (uri.scheme == "file") {
            val file = File(uri.path!!)
            return if (file.exists()) file.length() to file.lastModified() else throw IOException("No file")
        }
        val columns = arrayOf(Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED)
        return context.contentResolver.query(uri, columns, null, null, null)?.use {
            if (it.moveToFirst()) it.getLong(0) to it.getLong(1) else null
        } ?: throw IOException("No metadata for the document")
    }

    private fun hash(uri: Uri): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = context.contentResolver.openInputStream(uri) ?: throw IOException("No stream for the document")
        stream.use {
            val buffer = ByteArray(1 shl 20)
            while (true) {
                if (Thread.interrupted()) throw IOException("Interrupted")
                val count = it.read(buffer)
                if (count < 0) return digest.digest()
                digest.update(buffer, 0, count)
            }
        }
    }
}
