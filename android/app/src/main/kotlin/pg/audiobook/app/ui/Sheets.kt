package pg.audiobook.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt
import kotlinx.coroutines.launch
import pg.audiobook.app.R
import pg.audiobook.app.Shelf
import pg.audiobook.domain.Book
import pg.audiobook.domain.SplitRule
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.bookEnd
import pg.audiobook.domain.extensionOf
import pg.audiobook.domain.globalPosition
import pg.audiobook.library.Backup
import pg.audiobook.library.BookProblem
import pg.audiobook.library.FileState
import pg.audiobook.library.LibraryBook
import pg.audiobook.library.PastPlace
import pg.audiobook.library.SourceKind
import pg.audiobook.library.SourceState
import pg.audiobook.library.TrackFile
import pg.audiobook.media.PlayerState

private const val BIG_JUMP_MS = 5 * 60_000L

@Composable
fun Sheets(navigation: Navigation, state: PlayerState, shelf: Shelf) {
    val model = navigation.model
    val close = { navigation.dialog = null }
    fun row(id: Long) = shelf.books.firstOrNull { it.id == id }
    when (val dialog = navigation.dialog) {
        null -> Unit
        is Dialog.Details -> row(dialog.book)?.let { DetailsSheet(navigation, state, it) }
        is Dialog.Files -> row(dialog.book)?.let { FilesSheet(navigation, it, shelf) }
        is Dialog.StartOver -> Sheet(stringResource(R.string.start_over_title), close) {
            Paragraph(stringResource(R.string.start_over_text, dialog.book.title))
            PrimaryButton(stringResource(R.string.start_over)) { navigation.startOver(dialog.book.id) }
            SecondaryButton(stringResource(R.string.cancel), onClick = close)
        }
        is Dialog.Changed -> Sheet(stringResource(R.string.changed_title), close) {
            Paragraph(stringResource(R.string.changed_question, dialog.book.title))
            Choice(stringResource(R.string.changed_yes), stringResource(R.string.changed_yes_text)) {
                close()
                navigation.writing { model.acceptChanged(dialog.book.id) }
            }
            Choice(stringResource(R.string.changed_no), stringResource(R.string.changed_no_text)) {
                close()
                navigation.writing { model.separateChanged(dialog.book.id) }
            }
            SecondaryButton(stringResource(R.string.decide_later), onClick = close)
        }
        is Dialog.Jump -> state.book?.let { JumpSheet(navigation, state, it, dialog.to) }
        Dialog.Accept -> state.book?.let { AcceptSheet(navigation, state, it) }
        Dialog.Speed -> state.listening?.let { SpeedSheet(navigation, state, it.ratePercent) }
        Dialog.DefaultSpeed -> {
            val settings by model.settings.collectAsStateWithLifecycle()
            Sheet(stringResource(R.string.default_speed), close) {
                RateEditor(settings.defaultRatePercent) { model.save(settings.copy(defaultRatePercent = it)) }
                Paragraph(stringResource(R.string.default_speed_note))
                PrimaryButton(stringResource(R.string.done), close)
            }
        }
        Dialog.Rewind -> RewindSheet(navigation)
        Dialog.Add -> Sheet(stringResource(R.string.add_books), close) {
            AddChoices(navigation)
            SettingRow(stringResource(R.string.sources), "${shelf.sources.size}") { navigation.dialog = Dialog.Sources }
            Note(stringResource(R.string.add_note))
        }
        Dialog.Sources -> SourcesSheet(navigation, shelf)
        is Dialog.SourceInfo -> SourceSheet(navigation, shelf, dialog.source)
        is Dialog.RemoveSource -> Sheet(stringResource(R.string.source_remove_title), close, { navigation.dialog = Dialog.SourceInfo(dialog.source.id) }) {
            Paragraph(stringResource(R.string.source_remove_text, dialog.source.name))
            PrimaryButton(stringResource(R.string.source_remove)) {
                navigation.dialog = Dialog.Sources
                navigation.writing { model.remove(dialog.source) }
            }
            SecondaryButton(stringResource(R.string.cancel)) { navigation.dialog = Dialog.SourceInfo(dialog.source.id) }
        }
        is Dialog.Split -> Sheet(stringResource(R.string.split_title), close) {
            val files = dialog.files
            fun decide(rule: SplitRule) {
                close()
                navigation.writing { model.decide(files, rule) }
            }
            Paragraph(stringResource(R.string.split_text, files.name, countText(files)))
            Choice(stringResource(R.string.split_one), stringResource(R.string.split_one_text)) { decide(SplitRule.ONE_BOOK) }
            if (files.folders > 1) Choice(stringResource(R.string.split_folder), booksText(files.folders)) { decide(SplitRule.BOOK_PER_FOLDER) }
            Choice(stringResource(R.string.split_file), booksText(files.files)) { decide(SplitRule.BOOK_PER_FILE) }
            Choice(stringResource(R.string.split_skip), stringResource(R.string.split_skip_text)) { decide(SplitRule.SKIP) }
        }
        Dialog.Backups -> BackupsSheet(navigation)
        is Dialog.Restore -> Sheet(stringResource(R.string.restore_title), close, { navigation.dialog = Dialog.Backups }) {
            Paragraph(stringResource(R.string.restore_text, date(dialog.backup.atMs)))
            PrimaryButton(stringResource(R.string.restore_ok)) {
                close()
                navigation.writing {
                    navigation.page = Page.LIBRARY
                    model.restore(dialog.backup)
                }
            }
            SecondaryButton(stringResource(R.string.cancel)) { navigation.dialog = Dialog.Backups }
        }
        is Dialog.History -> row(dialog.book)?.let { HistorySheet(navigation, it) }
        is Dialog.RemoveBook -> Sheet(stringResource(R.string.remove_title), close, { navigation.dialog = Dialog.Details(dialog.book.id) }) {
            Paragraph(stringResource(R.string.remove_text, dialog.book.title))
            SecondaryButton(stringResource(R.string.remove_book), isDanger = true) { navigation.removeBook(dialog.book.id) }
            SecondaryButton(stringResource(R.string.keep)) { navigation.dialog = Dialog.Details(dialog.book.id) }
        }
        Dialog.Devices -> DevicesSheet(navigation, state, shelf)
        Dialog.Pair -> PairSheet(navigation)
        is Dialog.ConfirmPair -> ConfirmPairSheet(navigation, dialog.scanned)
        is Dialog.Address -> AddressSheet(navigation, dialog.code)
        Dialog.Unpair -> UnpairSheet(navigation)
        Dialog.Storage -> Sheet(stringResource(R.string.storage_title), close) {
            Paragraph(stringResource(R.string.storage_text))
            PrimaryButton(stringResource(R.string.storage_retry)) {
                close()
                model.store.retryNow()
            }
            SecondaryButton(stringResource(R.string.keep_listening), onClick = close)
        }
    }
}

/** Questions of the player, which come up by themselves. */
@Composable
fun PlayerQuestions(navigation: Navigation, state: PlayerState, shelf: Shelf) {
    val book = state.book ?: return
    val player = navigation.player
    var dismissed by remember { mutableStateOf<Any?>(null) }
    val broken = state.brokenTrack
    if (navigation.dialog != null) return
    val row = shelf.books.firstOrNull { it.id == book.id }
    val isGone = row?.problem == BookProblem.GONE
    if (broken != null && isGone && dismissed != book.id) {
        Sheet(stringResource(R.string.problem_gone), { dismissed = book.id }) {
            Paragraph(stringResource(R.string.gone_text))
            PrimaryButton(stringResource(R.string.restore_access)) { navigation.restoreAccess(book.id) }
            SecondaryButton(stringResource(R.string.not_now)) { dismissed = book.id }
        }
    } else if (broken != null && row?.problem == BookProblem.CHANGED && dismissed != book.id to broken) {
        Sheet(stringResource(R.string.problem_changed), { dismissed = book.id to broken }) {
            Paragraph(stringResource(R.string.changed_text))
            PrimaryButton(stringResource(R.string.check_change)) { navigation.dialog = Dialog.Changed(row) }
            SecondaryButton(stringResource(R.string.not_now)) { dismissed = book.id to broken }
        }
    } else if (broken != null && !isGone && dismissed != book.id to broken) {
        Sheet(stringResource(R.string.broken_title), { dismissed = book.id to broken }) {
            val name = book.tracks[broken].path.substringAfterLast('/')
            Paragraph(stringResource(R.string.broken_text, name, placeText(book, player.durationsMs, player.place)))
            PrimaryButton(stringResource(R.string.try_again), player::retryBrokenTrack)
            if (broken < book.tracks.lastIndex) SecondaryButton(stringResource(R.string.skip_file), onClick = player::skipBrokenTrack)
            SecondaryButton(stringResource(R.string.show_details)) {
                dismissed = book.id to broken
                navigation.dialog = Dialog.Files(book.id)
            }
        }
    } else if (state.asksToFinish && dismissed != state.listening?.place) {
        Sheet(stringResource(R.string.finish_title), { dismissed = state.listening?.place }) {
            val furthest = state.listening?.furthest ?: TrackPosition.START
            val furthestText = placeText(book, player.durationsMs, furthest)
            Paragraph(stringResource(R.string.finish_text, percentText(player.durationsMs, furthest) ?: furthestText))
            PrimaryButton(stringResource(R.string.mark_finished)) { navigation.writing(player::finish) }
            SecondaryButton(stringResource(R.string.back_to, furthestText)) { player.jump(furthest) }
        }
    }
}

@Composable
private fun DetailsSheet(navigation: Navigation, state: PlayerState, row: LibraryBook) {
    val loaded by produceState<Book?>(state.book?.takeIf { it.id == row.id }, row) { value = navigation.model.describe(row.id) ?: value }
    Sheet(stringResource(R.string.book_details), { navigation.dialog = null }) {
        Row(Modifier.padding(vertical = 16.dp), Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            Cover(row.coverHash, row.title, 84.dp)
            Column {
                Text(row.title, color = palette.ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                row.author?.let { Text(it, color = palette.sub, fontSize = 15.sp) }
            }
        }
        val book = loaded ?: return@Sheet
        val isOpen = state.book?.id == row.id
        val listening = (if (isOpen) state.listening else null) ?: book.listening
        Fact(stringResource(R.string.narrator), book.narrator ?: stringResource(R.string.no_data))
        Fact(stringResource(R.string.length), row.lengthMs?.let(::clock) ?: stringResource(R.string.unknown))
        Fact(stringResource(R.string.chapters), "${book.chapters.size}")
        val formats = book.tracks.map { extensionOf(it.path).uppercase() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
        Fact(stringResource(R.string.format), listOf(formats, filesText(row.files)).filter { it.isNotEmpty() }.joinToString(" · "))
        val furthest = globalPosition(book.durationsMs, listening.furthest)
        val length = bookEnd(book.durationsMs)
        val percent = when {
            listening.finishedAtMs != null -> "100%"
            furthest == null || length == null || length == 0L -> stringResource(R.string.progress_unknown)
            else -> "${100 * furthest / length}%"
        }
        Fact(stringResource(R.string.progress), percent)
        Fact(stringResource(R.string.position), placeText(book, book.durationsMs, if (isOpen) navigation.player.place else listening.place))
        row.problem?.let { Paragraph(stringResource(problemText(it)), isWarning = true) }
        if (row.isOnlyOnMac) Paragraph(stringResource(R.string.on_mac_only_text))
        when (row.problem) {
            BookProblem.GONE -> PrimaryButton(stringResource(R.string.restore_access)) { navigation.restoreAccess(row.id) }
            BookProblem.CHANGED -> PrimaryButton(stringResource(R.string.check_change)) { navigation.dialog = Dialog.Changed(row) }
            else -> if (!row.isOnlyOnMac) PrimaryButton(stringResource(R.string.open_player)) { navigation.openBook(row.id) }
        }
        if (row.hasCopy) SettingRow(stringResource(R.string.files), filesText(row.files)) { navigation.dialog = Dialog.Files(row.id) }
        val history by produceState(emptyList<PastPlace>(), row) { value = navigation.model.history(row.id) }
        if (history.isNotEmpty()) SettingRow(stringResource(R.string.history), "${history.size}") { navigation.dialog = Dialog.History(row.id) }
        val isFinished = listening.finishedAtMs != null
        SecondaryButton(stringResource(if (isFinished) R.string.unmark_finished else R.string.mark_finished)) { navigation.setFinished(row.id, !isFinished) }
        val isStarted = row.isStarted || isFinished
        if (isStarted && row.hasCopy && row.problem != BookProblem.GONE) {
            SecondaryButton(stringResource(R.string.start_over)) { navigation.dialog = Dialog.StartOver(row) }
        }
        if (isStarted && !isFinished) {
            SecondaryButton(stringResource(if (row.isShelved) R.string.unshelve else R.string.shelve)) { navigation.setShelved(row.id, !row.isShelved) }
        }
        val mac by navigation.model.mac.state.collectAsStateWithLifecycle()
        if (!row.hasCopy && (!row.isOnPartner || mac.mac == null)) {
            SecondaryButton(stringResource(R.string.remove_book), isDanger = true) { navigation.dialog = Dialog.RemoveBook(row) }
        }
    }
}

@Composable
private fun HistorySheet(navigation: Navigation, row: LibraryBook) {
    val book by produceState<Book?>(null, row) { value = navigation.model.describe(row.id) }
    val history by produceState<List<PastPlace>?>(null, row) { value = navigation.model.history(row.id) }
    Sheet(stringResource(R.string.history), { navigation.dialog = null }, { navigation.dialog = Dialog.Details(row.id) }) {
        val shown = book ?: return@Sheet
        history?.forEach { past ->
            val place = placeText(shown, shown.durationsMs, past.entry.place)
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(place, color = palette.ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text(date(past.entry.atMs), color = palette.sub, fontSize = 13.sp)
                }
                when {
                    past.isUndone -> Text(stringResource(R.string.undone), color = palette.sub, fontSize = 14.sp)
                    row.hasCopy -> {
                        val label = stringResource(R.string.undo_to, place)
                        LinkButton(stringResource(R.string.undo), Modifier.semantics { contentDescription = label }) { navigation.undo(row.id, past) }
                    }
                }
            }
            HorizontalDivider(color = palette.line)
        }
        if (history?.isEmpty() == true) Paragraph(stringResource(R.string.history_empty))
        Note(stringResource(R.string.history_note))
    }
}

@Composable
private fun FilesSheet(navigation: Navigation, book: LibraryBook, shelf: Shelf) {
    val files by produceState(emptyList<TrackFile>(), book, shelf) { value = navigation.model.files(book.id) }
    Sheet(stringResource(R.string.files), { navigation.dialog = null }, { navigation.dialog = Dialog.Details(book.id) }) {
        files.forEach { file ->
            Column {
                Text(file.name.ifEmpty { stringResource(R.string.file_missing) }, Modifier.padding(top = 10.dp), palette.ink, fontSize = 15.sp)
                val problem = when (file.state) {
                    FileState.CHANGED -> R.string.file_changed
                    FileState.DAMAGED -> R.string.file_unreadable
                    FileState.MISSING -> R.string.file_missing
                    else -> null
                }
                Text(
                    if (problem != null) stringResource(problem) else file.durationMs?.let(::clock) ?: stringResource(R.string.file_unknown_length),
                    Modifier.padding(bottom = 10.dp), if (problem != null) palette.warn else palette.sub, fontSize = 13.sp,
                )
                HorizontalDivider(color = palette.line)
            }
        }
        if (book.problem == BookProblem.DAMAGED) {
            PrimaryButton(stringResource(R.string.try_again)) { navigation.writing { navigation.model.retryDamaged(book.id) } }
        }
        if (book.problem == BookProblem.INCOMPLETE) {
            PrimaryButton(stringResource(R.string.check_again)) { navigation.startImport() }
        }
        Note(stringResource(R.string.files_note))
    }
}

@Composable
private fun JumpSheet(navigation: Navigation, state: PlayerState, book: Book, to: TrackPosition) {
    val durations = navigation.player.durationsMs
    val close = { navigation.dialog = null }
    Sheet(stringResource(R.string.jump_title, placeText(book, durations, to)), close) {
        val chapter = book.chapterIndex(to)?.let { book.chapters[it].title } ?: book.title
        Paragraph(stringResource(R.string.jump_from, chapter, placeText(book, durations, navigation.player.place)))
        val furthest = state.listening?.furthest ?: TrackPosition.START
        val past = pg.audiobook.domain.distanceMs(furthest, to, durations)
        if (to > furthest && (past == null || past > BIG_JUMP_MS)) Note(stringResource(R.string.jump_big))
        PrimaryButton(stringResource(R.string.jump_ok)) { navigation.jumpNow(to) }
        SecondaryButton(stringResource(R.string.jump_stay), onClick = close)
    }
}

@Composable
private fun AcceptSheet(navigation: Navigation, state: PlayerState, book: Book) {
    val player = navigation.player
    val furthest = state.listening?.furthest ?: TrackPosition.START
    val close = { navigation.dialog = null }
    Sheet(stringResource(R.string.accept_title, placeText(book, player.durationsMs, player.place)), close) {
        val from = placeText(book, player.durationsMs, furthest)
        Paragraph(stringResource(R.string.accept_text, from))
        PrimaryButton(stringResource(R.string.accept_progress)) {
            close()
            navigation.writing(player::acceptProgress)
        }
        SecondaryButton(stringResource(R.string.back_to, from)) { navigation.jumpNow(furthest) }
        SecondaryButton(stringResource(R.string.not_now), onClick = close)
    }
}

@Composable
private fun SpeedSheet(navigation: Navigation, state: PlayerState, percent: Int) {
    val close = { navigation.dialog = null }
    Sheet(stringResource(R.string.speed), close) {
        RateEditor(percent, navigation.player::setRate)
        val durations = navigation.player.durationsMs
        val length = bookEnd(durations)
        val place = state.book?.let { globalPosition(durations, navigation.player.place) }
        Paragraph(
            if (length == null || place == null) stringResource(R.string.left_unknown)
            else stringResource(R.string.left, duration(maxOf(0, length - place) * 100 / percent)),
        )
        PrimaryButton(stringResource(R.string.done), close)
    }
}

@Composable
private fun ColumnScope.RateEditor(percent: Int, onChange: (Int) -> Unit) {
    fun change(next: Int) = onChange(next.coerceIn(50, 300))
    val label = stringResource(R.string.speed)
    val value = rate(percent)
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        IconButton(R.drawable.ic_minus, stringResource(R.string.slower), { change(percent - 5) })
        Text(value, color = palette.ink, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
        IconButton(R.drawable.ic_plus, stringResource(R.string.faster), { change(percent + 5) })
    }
    Slider(
        percent / 5f, { change(it.roundToInt() * 5) }, valueRange = 10f..60f,
        modifier = Modifier.semantics {
            contentDescription = label
            stateDescription = value
        },
    )
    FlowRow(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Arrangement.spacedBy(8.dp), maxItemsInEachRow = 4) {
        listOf(100, 110, 120, 125, 150, 175, 200).forEach { preset ->
            val shape = RoundedCornerShape(8.dp)
            val isChosen = preset == percent
            Box(
                Modifier.weight(1f).heightIn(min = 44.dp).clip(shape).background(if (isChosen) palette.tint else palette.panel)
                    .border(1.dp, if (isChosen) palette.tint else palette.line, shape).clickable(role = Role.Button) { change(preset) },
                Alignment.Center,
            ) { Text(rate(preset), color = if (isChosen) palette.accent else palette.ink, fontSize = 14.sp) }
        }
    }
}

@Composable
fun AddChoices(navigation: Navigation) {
    fun add(kind: SourceKind) {
        navigation.dialog = null
        navigation.writing { navigation.pickFolder(FolderUse(kind)) }
    }
    Choice(stringResource(R.string.add_library), stringResource(R.string.add_library_text)) { add(SourceKind.LIBRARY) }
    Choice(stringResource(R.string.add_book), stringResource(R.string.add_book_text)) { add(SourceKind.BOOK) }
}

private val SourceState.isLost get() = this == SourceState.UNAVAILABLE || this == SourceState.NO_PERMISSION

@Composable
private fun SourcesSheet(navigation: Navigation, shelf: Shelf) = Sheet(stringResource(R.string.sources), { navigation.dialog = null }) {
    if (shelf.sources.isEmpty()) Paragraph(stringResource(R.string.no_sources))
    shelf.sources.forEach { source ->
        SettingRow(source.name, if (source.state.isLost) stringResource(R.string.no_access) else booksText(source.books)) {
            navigation.dialog = Dialog.SourceInfo(source.id)
        }
    }
    PrimaryButton(stringResource(R.string.add_books)) { navigation.dialog = Dialog.Add }
    if (shelf.sources.isNotEmpty()) SecondaryButton(stringResource(R.string.check_now)) { navigation.startImport() }
    Note(stringResource(R.string.sources_note))
}

@Composable
private fun SourceSheet(navigation: Navigation, shelf: Shelf, id: Long) {
    val source = shelf.sources.firstOrNull { it.id == id } ?: return
    val move = {
        navigation.dialog = null
        navigation.writing { navigation.pickFolder(FolderUse(source.kind, source.id)) }
    }
    Sheet(source.name, { navigation.dialog = null }, { navigation.dialog = Dialog.Sources }) {
        if (source.state.isLost) {
            Paragraph(stringResource(R.string.source_lost), isWarning = true)
            PrimaryButton(stringResource(R.string.restore_access), move)
        } else {
            Paragraph(stringResource(R.string.source_holds, booksText(source.books)))
        }
        SecondaryButton(stringResource(R.string.check_now)) { navigation.startImport() }
        if (!source.state.isLost) SecondaryButton(stringResource(R.string.source_move), onClick = move)
        SecondaryButton(stringResource(R.string.source_remove), isDanger = true) { navigation.dialog = Dialog.RemoveSource(source) }
    }
}

@Composable
private fun BackupsSheet(navigation: Navigation) {
    val scope = rememberCoroutineScope()
    var changes by remember { mutableStateOf(0) }
    var hasFailed by remember { mutableStateOf(false) }
    val backups by produceState(emptyList<Backup>(), changes) { value = navigation.model.backups() }
    Sheet(stringResource(R.string.backups), { navigation.dialog = null }) {
        Paragraph(stringResource(R.string.backups_text))
        backups.forEach { SettingRow(date(it.atMs), stringResource(R.string.restore)) { navigation.dialog = Dialog.Restore(it) } }
        if (hasFailed) Note(stringResource(R.string.backup_failed), isWarning = true)
        PrimaryButton(stringResource(R.string.backup_now)) {
            navigation.writing {
                scope.launch {
                    hasFailed = !navigation.model.backUp()
                    changes++
                }
            }
        }
    }
}
