package pg.audiobook.poc

import android.content.Context
import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import android.icu.util.ULocale
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.inspector.MetadataRetriever
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.withContext

private val extensions = setOf("m4b", "m4a", "mp3", "wav")

private data class FoundFile(val path: String, val uri: Uri)

suspend fun readTree(context: Context, tree: Uri): List<SavedTrack> = withContext(Dispatchers.IO) {
    val found = mutableListOf<FoundFile>()
    fun visit(documentId: String, prefix: String) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE)
        context.contentResolver.query(children, columns, null, null, null)?.use { cursor ->
            while (cursor.moveToNext()) {
                val id = cursor.getString(0)
                val path = "$prefix/${cursor.getString(1)}"
                if (cursor.getString(2) == Document.MIME_TYPE_DIR) {
                    visit(id, path)
                } else {
                    found += FoundFile(path, DocumentsContract.buildDocumentUriUsingTree(tree, id))
                }
            }
        }
    }
    visit(DocumentsContract.getTreeDocumentId(tree), "")
    toTracks(context, found)
}

suspend fun readFolder(context: Context, folder: File): List<SavedTrack> = withContext(Dispatchers.IO) {
    toTracks(context, folder.walkTopDown().filter { it.isFile }.map { FoundFile(it.path, Uri.fromFile(it)) }.toList())
}

private suspend fun toTracks(context: Context, files: List<FoundFile>): List<SavedTrack> {
    val natural = (Collator.getInstance(ULocale("pl")) as RuleBasedCollator).apply { numericCollation = true }
    return files
        .filter { it.path.substringAfterLast('.').lowercase() in extensions }
        .sortedWith { a, b -> natural.compare(a.path, b.path) }
        .map { SavedTrack(it.uri.toString(), it.path.substringAfterLast('/'), durationMs(context, it.uri)) }
}

@OptIn(UnstableApi::class)
private suspend fun durationMs(context: Context, uri: Uri): Long? = try {
    MetadataRetriever.Builder(context, MediaItem.fromUri(uri))
        .setMediaSourceFactory(mediaSourceFactory(context))
        .build()
        .use { it.retrieveDurationUs().await() }
        .takeIf { it != C.TIME_UNSET }
        ?.let { (it + 500) / 1000 }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}
