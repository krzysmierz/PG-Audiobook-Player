package pg.audiobook.poc

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import pg.audiobook.domain.BookRecord
import pg.audiobook.domain.BookState
import pg.audiobook.domain.Side
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.domain.TrackPosition
import pg.audiobook.link.PhoneSync

/** The same book on both devices: its place on the Mac, **Synchronizuj**, conflicts and **Cofnij**. */
@Composable
fun SyncSection(model: MacModel) {
    val state by model.state.collectAsState()
    val player by PlaybackService.player.collectAsState()
    val current = player ?: return
    val record by current.record.collectAsState()
    val openBook by current.book.collectAsState()
    val mine = record ?: return
    val view = state.sync

    Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (view.connected) {
            Text(macPlace(view.mac, openBook))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton({ model.synchronize() }, enabled = openBook != null && !view.syncing && view.transfer.progress == null && view.questions.none { it.book == openBook }) {
                    Text(stringResource(R.string.sync))
                }
            }
            Text(
                stringResource(if (openBook == null) R.string.sync_checking else R.string.sync_hint),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (view.syncing) Text(stringResource(R.string.sync_running))
        view.notice?.let {
            val ok = it == PhoneSync.Notice.SetOnMac || it == PhoneSync.Notice.SetByMac
            Text(text(it), color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
        }
        (view.questions.find { it.book == openBook } ?: view.questions.firstOrNull())?.let { question ->
            val here = if (question.book == openBook) mine else current.library.books[question.book]
            if (here != null) QuestionCard(question, here, question.book == openBook) { model.answer(question, it) }
        }
        mine.history.lastOrNull()?.let { last ->
            Text(stringResource(R.string.previous_place, place(last.place)))
            OutlinedButton({ current.undo() }) { Text(stringResource(R.string.undo)) }
        }
    }
    if (view.needsConfirmation) AlertDialog(
        onDismissRequest = { model.cancelSync() },
        title = { Text(stringResource(R.string.sync_active_title)) },
        text = { Text(stringResource(R.string.sync_active_text)) },
        confirmButton = { TextButton({ model.confirmSync() }) { Text(stringResource(R.string.sync_active_confirm)) } },
        dismissButton = { TextButton({ model.cancelSync() }) { Text(stringResource(R.string.cancel)) } },
    )
}

@Composable
private fun QuestionCard(question: PhoneSync.Question, mine: BookRecord, isOpen: Boolean, answer: (Side) -> Unit) {
    Text(stringResource(R.string.conflict_title), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(if (!isOpen) R.string.conflict_other_book else if (question.mac.cycle != mine.cycle) R.string.conflict_cycles else R.string.conflict_places))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ answer(Side.PHONE) }, enabled = !question.isAnswered) {
            Text(stringResource(R.string.conflict_phone, place(mine.place)))
        }
        Button({ answer(Side.MAC) }, enabled = !question.isAnswered) {
            Text(stringResource(R.string.conflict_mac, place(question.mac.place)))
        }
    }
    if (question.isAnswered) Text(stringResource(R.string.conflict_waiting))
}

@Composable
private fun macPlace(mac: BookState?, openBook: String?): String = when {
    mac == null -> stringResource(R.string.on_mac_nothing)
    mac.book == null || mac.book != openBook -> stringResource(R.string.on_mac_other, place(mac.place))
    mac.playing -> stringResource(R.string.on_mac_playing, place(mac.place))
    else -> stringResource(R.string.on_mac, place(mac.place))
}

@Composable
private fun place(position: TrackPosition): String {
    val seconds = position.offsetMs / 1000
    return stringResource(R.string.place, position.track + 1, "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60))
}

@Composable
private fun text(notice: PhoneSync.Notice) = stringResource(
    when (notice) {
        PhoneSync.Notice.SetOnMac -> R.string.sync_set_on_mac
        PhoneSync.Notice.SetByMac -> R.string.sync_set_by_mac
        PhoneSync.Notice.NoAnswer -> R.string.sync_no_answer
        PhoneSync.Notice.Storage -> R.string.sync_storage
        is PhoneSync.Notice.Refused -> notice.reason?.let(::refusalText) ?: R.string.refused_unknown
    },
)

/** Why the Mac refused. */
internal fun refusalText(reason: SyncRefusal) = when (reason) {
    SyncRefusal.NO_COPY -> R.string.refused_no_copy
    SyncRefusal.COPY_DIFFERS -> R.string.refused_copy_differs
    SyncRefusal.STORAGE -> R.string.refused_storage
    SyncRefusal.ACTIVE -> R.string.refused_active
    SyncRefusal.STALE -> R.string.refused_stale
    SyncRefusal.CONFLICT -> R.string.refused_conflict
    SyncRefusal.GRANT_EXPIRED -> R.string.refused_grant_expired
    SyncRefusal.GRANT_VOID -> R.string.refused_grant_void
    SyncRefusal.CHECKING -> R.string.refused_checking
    SyncRefusal.FILE_UNAVAILABLE -> R.string.refused_file_unavailable
    SyncRefusal.NO_OUTPUT -> R.string.refused_no_output
    SyncRefusal.AUDIO_BUSY -> R.string.refused_audio_busy
    SyncRefusal.LID_CLOSED -> R.string.refused_lid_closed
    SyncRefusal.NOT_PLAYING -> R.string.refused_not_playing
    SyncRefusal.BUSY -> R.string.refused_busy
    SyncRefusal.TAP_EXPIRED -> R.string.refused_tap_expired
}
