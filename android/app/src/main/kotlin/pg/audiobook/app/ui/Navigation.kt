package pg.audiobook.app.ui

import android.os.Parcelable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.parcelize.Parcelize
import pg.audiobook.app.AppModel
import pg.audiobook.domain.PairingCode
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.distanceMs
import pg.audiobook.library.Backup
import pg.audiobook.library.LibraryBook
import pg.audiobook.library.PastPlace
import pg.audiobook.library.SourceKind
import pg.audiobook.library.Source
import pg.audiobook.library.Undecided
import pg.audiobook.media.BookPlayer

private const val ASK_BEFORE_MS = 5 * 60_000L

enum class Page { PLAYER, LIBRARY, CHAPTERS, SETTINGS }

sealed interface Dialog {
    data class Details(val book: Long) : Dialog
    data class Files(val book: Long) : Dialog
    data class StartOver(val book: LibraryBook) : Dialog
    data class Changed(val book: LibraryBook) : Dialog
    data class Jump(val to: TrackPosition) : Dialog
    data object Accept : Dialog
    data object Speed : Dialog
    data object DefaultSpeed : Dialog
    data object Rewind : Dialog
    data object Add : Dialog
    data object Sources : Dialog
    data class SourceInfo(val source: Long) : Dialog
    data class RemoveSource(val source: Source) : Dialog
    data class Split(val files: Undecided) : Dialog
    data object Backups : Dialog
    data class Restore(val backup: Backup) : Dialog
    data object Storage : Dialog
    data class History(val book: Long) : Dialog
    data class RemoveBook(val book: LibraryBook) : Dialog
    data object Devices : Dialog
    data object Pair : Dialog

    /** [scanned] is the text of a QR code. */
    data class ConfirmPair(val scanned: String) : Dialog

    /** For pairing with [code], or for the paired Mac without one. */
    data class Address(val code: PairingCode?) : Dialog
    data object Unpair : Dialog
}

/** What a folder picked in the system screen is for: a new source, or a new place of [movedSource]. */
@Parcelize
data class FolderUse(val kind: SourceKind, val movedSource: Long? = null) : Parcelable

/** Where the user is and what the buttons do. */
class Navigation(
    val model: AppModel, val player: BookPlayer, private val scope: CoroutineScope, first: Page, shownDialog: MutableState<Dialog?>,
    val scanCode: () -> Unit, val pickFolder: (FolderUse) -> Unit,
) {
    var page by mutableStateOf(first)
    var dialog by shownDialog

    /** `false` when there is nothing to go back to. */
    fun back(): Boolean {
        page = when (page) {
            Page.LIBRARY -> return false
            Page.CHAPTERS -> Page.PLAYER
            else -> Page.LIBRARY
        }
        return true
    }

    fun startImport() = writing { model.startImport(isManual = true) }

    fun openBook(id: Long) = scope.launch {
        dialog = null
        if (model.open(id)) page = Page.PLAYER
    }

    /** What cannot be kept only in memory has to wait until the disk takes writes again. */
    fun writing(action: () -> Unit) {
        if (model.store.isNotSaved.value) dialog = Dialog.Storage else action()
    }

    /** The button in a row of the list. */
    fun listen(book: LibraryBook) {
        val state = player.state.value
        when {
            state.book?.id == book.id -> togglePlay()
            book.isFinished -> dialog = Dialog.StartOver(book)
            else -> scope.launch {
                if (!model.open(book.id)) return@launch
                if (book.isShelved) model.setShelved(book.id, false)
                player.play()
            }
        }
    }

    /** The button of the open book. */
    fun togglePlay() {
        val state = player.state.value
        val book = state.book ?: return
        val row = model.shelf.value?.books?.firstOrNull { it.id == book.id }
        when {
            state.isPlaying -> player.pause()
            state.listening?.finishedAtMs != null && row != null -> dialog = Dialog.StartOver(row)
            else -> {
                if (row?.isShelved == true) model.setShelved(book.id, false)
                player.play()
            }
        }
    }

    fun startOver(book: Long) = writing {
        dialog = null
        scope.launch {
            // Another book could be open, and it must keep its progress.
            if (!model.open(book)) return@launch
            player.startOver()
            page = Page.PLAYER
            player.play()
        }
    }

    /** A far place picked by a touch can be a mistake. */
    fun jump(to: TrackPosition) {
        val distance = distanceMs(player.place, to, player.durationsMs)
        if (distance == null || abs(distance) > ASK_BEFORE_MS) dialog = Dialog.Jump(to) else jumpNow(to)
    }

    fun jumpNow(to: TrackPosition) {
        dialog = null
        player.jump(to)
        if (page == Page.CHAPTERS) page = Page.PLAYER
    }

    fun setFinished(book: Long, isFinished: Boolean) = writing {
        val isOpen = player.state.value.book?.id == book
        when {
            isOpen && isFinished -> player.finish()
            isOpen -> player.unfinish()
            else -> model.change(book) { by -> if (isFinished) finish(by, System.currentTimeMillis()) else unfinish(by) }
        }
        dialog = null
    }

    fun setShelved(book: Long, isShelved: Boolean) = writing {
        if (isShelved && player.state.value.book?.id == book) player.pause()
        model.setShelved(book, isShelved)
        dialog = null
        page = Page.LIBRARY
    }

    fun undo(book: Long, past: PastPlace) = writing {
        dialog = null
        scope.launch {
            if (!model.open(book)) return@launch
            model.undo(past)
            page = Page.PLAYER
        }
    }

    fun removeBook(book: Long) = writing {
        dialog = null
        model.removeBook(book)
    }

    /** The files are gone. The same folder can be pointed to again, also in a new place. */
    fun restoreAccess(book: Long) = writing {
        dialog = null
        scope.launch { pickFolder(model.sourceOf(book)?.let { FolderUse(it.kind, it.id) } ?: FolderUse(SourceKind.LIBRARY)) }
    }
}
