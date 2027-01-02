package pg.audiobook.library

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import pg.audiobook.domain.extensionOf
import pg.audiobook.domain.folderOf

/** The path is relative to the source. */
data class SourceFile(val path: String, val uri: String, val size: Long, val modifiedMs: Long)

class Listing(val audio: List<SourceFile>, val images: List<SourceFile>)

/** The folder is gone for now, for example on a removed card. A [SecurityException] means a lost permission. */
class SourceUnavailable(cause: Throwable? = null) : IOException("The folder is not available", cause)

/** Read-only access to the folders picked by the user. */
interface SourceReader {
    fun list(location: String): Listing

    /** Finds only these files, without walking the whole source. */
    fun find(location: String, paths: Collection<String>): Map<String, SourceFile>
    fun open(uri: String): FileInputStream
}

/** Uris by track. A file of another size waits for the import, because it can be another recording. */
fun SourceReader.locate(files: List<BookFile>): Map<Long, String> = files.groupBy { it.location }.flatMap { (location, inside) ->
    try {
        val found = find(location, inside.map { it.path })
        inside.mapNotNull { file -> found[file.path]?.takeIf { it.size == file.size }?.let { file.trackId to it.uri } }
    } catch (e: IOException) {
        emptyList()
    } catch (e: SecurityException) {
        emptyList()
    }
}.toMap()

private val audio = setOf("m4b", "m4a", "mp3", "wav")
private val images = setOf("jpg", "jpeg", "png", "webp")

class DocumentTrees(private val resolver: ContentResolver) : SourceReader {
    private class Entry(val id: String, val name: String, val isFolder: Boolean, val size: Long, val modifiedMs: Long)

    override fun list(location: String): Listing {
        val tree = Uri.parse(location)
        val found = mutableListOf<SourceFile>()
        fun visit(folder: String, prefix: String) {
            children(tree, folder).forEach { entry ->
                val path = prefix + entry.name
                when {
                    // Also the files with attributes that macOS leaves on memory cards.
                    entry.name.startsWith(".") -> Unit
                    entry.isFolder -> visit(entry.id, "$path/")
                    else -> found += entry.toFile(tree, path)
                }
            }
        }
        visit(DocumentsContract.getTreeDocumentId(tree), "")
        return Listing(found.filter { extensionOf(it.path) in audio }, found.filter { extensionOf(it.path) in images })
    }

    override fun find(location: String, paths: Collection<String>): Map<String, SourceFile> {
        val tree = Uri.parse(location)
        val folders = mutableMapOf<String, Map<String, Entry>>()
        fun entries(folder: String): Map<String, Entry> = folders.getOrPut(folder) {
            val id = if (folder.isEmpty()) DocumentsContract.getTreeDocumentId(tree)
            else entries(folderOf(folder))[folder.substringAfterLast('/')]?.id
            id?.let { children(tree, it).associateBy { entry -> entry.name } }.orEmpty()
        }
        return paths.mapNotNull { path -> entries(folderOf(path))[path.substringAfterLast('/')]?.let { path to it.toFile(tree, path) } }.toMap()
    }

    override fun open(uri: String): FileInputStream = try {
        ParcelFileDescriptor.AutoCloseInputStream(resolver.openFileDescriptor(Uri.parse(uri), "r") ?: throw FileNotFoundException(uri))
    } catch (e: IllegalArgumentException) {
        throw FileNotFoundException(uri).initCause(e)
    }

    private fun Entry.toFile(tree: Uri, path: String) =
        SourceFile(path, DocumentsContract.buildDocumentUriUsingTree(tree, id).toString(), size, modifiedMs)

    private fun children(tree: Uri, folder: String): List<Entry> {
        val columns = arrayOf(
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE,
            Document.COLUMN_LAST_MODIFIED,
        )
        val cursor = try {
            resolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, folder), columns, null, null, null)
        } catch (e: IllegalArgumentException) {
            throw SourceUnavailable(e)
        } ?: throw SourceUnavailable()
        return cursor.use {
            buildList {
                while (it.moveToNext()) {
                    add(Entry(it.getString(0), it.getString(1), it.getString(2) == Document.MIME_TYPE_DIR, it.getLong(3), it.getLong(4)))
                }
            }
        }
    }
}
