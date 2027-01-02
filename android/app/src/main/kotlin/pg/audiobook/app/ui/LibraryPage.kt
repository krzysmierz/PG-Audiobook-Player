package pg.audiobook.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import pg.audiobook.app.AppModel
import pg.audiobook.app.ImportProgress
import pg.audiobook.app.LibraryView
import pg.audiobook.app.R
import pg.audiobook.app.Shelf
import pg.audiobook.domain.naturalOrder
import pg.audiobook.library.BookProblem
import pg.audiobook.library.LibraryBook
import pg.audiobook.library.Undecided
import pg.audiobook.media.PlayerState

private val viewNames = listOf(
    LibraryView.CONTINUE to R.string.view_continue, LibraryView.ALL to R.string.view_all, LibraryView.RECENT to R.string.view_recent,
    LibraryView.FINISHED to R.string.view_finished, LibraryView.ON_MAC to R.string.view_on_mac,
    LibraryView.ATTENTION to R.string.view_attention,
)

/** Only known from the Mac. The other views show what can be played here. */
val LibraryBook.isOnlyOnMac get() = !hasCopy && isOnPartner

internal fun List<LibraryBook>.inView(view: LibraryView): List<LibraryBook> = filter { it.isOnlyOnMac == (view == LibraryView.ON_MAC) }.sorted(view)

private fun List<LibraryBook>.sorted(view: LibraryView): List<LibraryBook> = when (view) {
    LibraryView.CONTINUE -> filter { it.isStarted && !it.isFinished && !it.isShelved }.sortedByDescending { it.listenedAtMs ?: 0 }
    LibraryView.ALL, LibraryView.ON_MAC -> sortedWith(compareBy(naturalOrder) { it.title })
    LibraryView.RECENT -> sortedByDescending { it.addedAtMs }
    LibraryView.FINISHED -> filter { it.isFinished }.sortedWith(compareBy(naturalOrder) { it.title })
    LibraryView.ATTENTION -> filter { it.problem != null }.sortedWith(compareBy(naturalOrder) { it.title })
}

@Composable
fun LibraryPage(navigation: Navigation, state: PlayerState, shelf: Shelf) {
    val model = navigation.model
    val importing by model.importing.collectAsStateWithLifecycle()
    val showsCovers by model.local.showsCovers.collectAsStateWithLifecycle()
    var view by remember {
        mutableStateOf(model.local.view ?: if (shelf.books.inView(LibraryView.CONTINUE).isEmpty()) LibraryView.ALL else LibraryView.CONTINUE)
    }
    val books = remember(shelf, view) { shelf.books.inView(view) }
    val problems = shelf.undecided.size + shelf.books.count { it.problem != null }
    Column(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
        importing?.let { ImportBar(navigation, it) }
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            ViewPicker(view, hasMacBooks = shelf.books.any { it.isOnlyOnMac }) {
                view = it
                model.local.view = it
            }
            IconButton(R.drawable.ic_plus, stringResource(R.string.add_books), { navigation.dialog = Dialog.Add })
        }
        if (view != LibraryView.ATTENTION && problems > 0) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(8.dp)).background(palette.panel).padding(start = 12.dp, end = 8.dp),
                Arrangement.SpaceBetween, Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.attention_count, problems), color = palette.warn, fontSize = 14.sp)
                LinkButton(stringResource(R.string.show)) { view = LibraryView.ATTENTION }
            }
        }
        key(view) {
            LazyColumn(Modifier.fillMaxSize(), rememberLazyListState()) {
                if (view == LibraryView.ATTENTION) {
                    items(shelf.undecided, { "${it.sourceId}/${it.path}" }) { UndecidedRow(it) { navigation.dialog = Dialog.Split(it) } }
                    items(books, { it.id }) { ProblemRow(navigation, it) }
                    if (problems == 0) item { Paragraph(stringResource(R.string.nothing_wrong)) }
                } else {
                    items(books, { it.id }) { BookRow(navigation, it, showsCovers, state.book?.id == it.id && state.isPlaying) }
                    if (books.isEmpty()) item { Paragraph(stringResource(R.string.empty_view)) }
                }
            }
        }
    }
}

@Composable
private fun ViewPicker(view: LibraryView, hasMacBooks: Boolean, onChange: (LibraryView) -> Unit) = Box {
    var isOpen by remember { mutableStateOf(false) }
    val names = viewNames.filter { (value) -> value != LibraryView.ON_MAC || hasMacBooks || view == value }.map { (value, name) -> value to stringResource(name) }
    Row(
        Modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
            .clickable(role = Role.DropdownList, onClickLabel = stringResource(R.string.library_view)) { isOpen = true }.padding(end = 8.dp),
        Arrangement.spacedBy(6.dp), Alignment.CenterVertically,
    ) {
        Text(names.first { it.first == view }.second, color = palette.ink, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        PgIcon(R.drawable.ic_chevron_down, 18.dp, palette.sub)
    }
    Options(isOpen, names, { isOpen = false }, onChange)
}

@Composable
private fun ImportBar(navigation: Navigation, progress: ImportProgress) = Column(Modifier.padding(bottom = 8.dp)) {
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        val text = if (progress.isRunning) R.string.importing else R.string.import_stopped
        OneLine(stringResource(text, progress.done, progress.total), Modifier.weight(1f), size = 13)
        if (progress.isRunning) {
            LinkButton(stringResource(R.string.stop)) { navigation.model.cancelImport() }
        } else {
            LinkButton(stringResource(R.string.go_on)) { navigation.startImport() }
            IconButton(R.drawable.ic_x, stringResource(R.string.dismiss_import), navigation.model::dismissImport)
        }
    }
    ProgressLine(progress.done.toFloat() / maxOf(1, progress.total))
}

@Composable
private fun BookRow(navigation: Navigation, book: LibraryBook, showsCover: Boolean, isPlaying: Boolean) = Column {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val isGone = book.problem == BookProblem.GONE || book.isOnlyOnMac
        Row(
            Modifier.weight(1f).clickable { if (isGone) navigation.dialog = Dialog.Details(book.id) else navigation.openBook(book.id) }
                .padding(vertical = 14.dp),
            Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
        ) {
            if (showsCover) Cover(book.coverHash, book.title, 64.dp)
            Column(Modifier.weight(1f)) {
                OneLine(book.title, color = palette.ink, size = 16, weight = FontWeight.SemiBold)
                book.author?.let { OneLine(it) }
                val length = book.lengthMs
                val percent = percent(book)
                if (percent != null) ProgressLine(percent / 100f)
                val info = when {
                    book.problem != null -> stringResource(problemName(book.problem!!))
                    book.isOnlyOnMac -> stringResource(R.string.on_mac_only)
                    book.isFinished -> stringResource(R.string.finished)
                    book.isShelved -> stringResource(R.string.shelved)
                    length == null -> stringResource(R.string.length_unknown)
                    else -> duration(maxOf(0, length - (book.placeMs ?: 0)) * 100 / book.ratePercent).let {
                        if (book.isStarted) stringResource(R.string.to_the_end, it) else it
                    }
                }
                OneLine(
                    if (percent == null) info else stringResource(R.string.progress_and, "$percent%", info), size = 12,
                    color = if (book.problem != null) palette.warn else palette.sub,
                )
            }
        }
        if (!isGone) {
            IconButton(
                if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play, stringResource(if (isPlaying) R.string.pause else R.string.play),
                { navigation.listen(book) }, size = 44.dp,
            )
        }
        IconButton(R.drawable.ic_info, stringResource(R.string.book_details), { navigation.dialog = Dialog.Details(book.id) }, size = 44.dp, tint = palette.sub)
    }
    HorizontalDivider(color = palette.line)
}

/** Null while the length of the book is unknown. */
fun percent(book: LibraryBook): Int? {
    if (book.isFinished) return 100
    val length = book.lengthMs?.takeIf { it > 0 } ?: return null
    return (100 * (book.furthestMs ?: return null) / length).toInt().coerceIn(0, 100)
}

fun problemName(problem: BookProblem) = when (problem) {
    BookProblem.GONE -> R.string.problem_gone
    BookProblem.CHANGED -> R.string.problem_changed
    BookProblem.DAMAGED -> R.string.problem_damaged
    BookProblem.INCOMPLETE -> R.string.problem_incomplete
}

fun problemText(problem: BookProblem) = when (problem) {
    BookProblem.GONE -> R.string.gone_text
    BookProblem.CHANGED -> R.string.changed_text
    BookProblem.DAMAGED -> R.string.damaged_text
    BookProblem.INCOMPLETE -> R.string.incomplete_text
}

@Composable
private fun FixRow(title: String, text: String, action: String, onClick: () -> Unit) = Column(Modifier.fillMaxWidth().padding(top = 12.dp)) {
    OneLine(title, color = palette.ink, size = 16, weight = FontWeight.SemiBold)
    Text(text, color = palette.sub, fontSize = 14.sp)
    LinkButton(action, onClick = onClick)
    HorizontalDivider(color = palette.line)
}

@Composable
private fun ProblemRow(navigation: Navigation, book: LibraryBook) = when (val problem = book.problem) {
    null -> Unit
    BookProblem.GONE -> FixRow(book.title, stringResource(problemText(problem)), stringResource(R.string.restore_access)) { navigation.restoreAccess(book.id) }
    BookProblem.CHANGED ->
        FixRow(book.title, stringResource(problemText(problem)), stringResource(R.string.check_change)) { navigation.dialog = Dialog.Changed(book) }
    BookProblem.DAMAGED, BookProblem.INCOMPLETE ->
        FixRow(book.title, stringResource(problemText(problem)), stringResource(R.string.show_files)) { navigation.dialog = Dialog.Files(book.id) }
}

@Composable
private fun UndecidedRow(files: Undecided, onClick: () -> Unit) =
    FixRow(files.name, stringResource(R.string.split_attention, countText(files)), stringResource(R.string.split_decide), onClick)

val Undecided.name get() = path.substringAfterLast('/').ifEmpty { sourceName }

@Composable
fun countText(files: Undecided): String = if (files.folders < 2) filesText(files.files) else stringResource(
    R.string.files_in_folders, filesText(files.files), pluralStringResource(R.plurals.folders, files.folders, files.folders),
)
