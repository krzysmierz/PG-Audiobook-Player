package pg.audiobook.poc

import android.Manifest.permission.POST_NOTIFICATIONS
import android.content.pm.PackageManager.PERMISSION_GRANTED
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import pg.audiobook.domain.SyncRefusal
import pg.audiobook.link.PhoneTransfer.Notice
import pg.audiobook.link.PhoneTransfer.Progress

/** One button in one place for **Przenieś odtwarzanie**, in either direction. */
@Composable
fun TransferSection(model: MacModel) {
    val context = LocalContext.current
    val state by model.state.collectAsState()
    val player by PlaybackService.player.collectAsState()
    val current = player ?: return
    val openBook by current.book.collectAsState()
    val plays by current.active.collectAsState()
    if (state.mac == null) return
    val view = state.sync.transfer
    val mac = state.sync.mac
    val macPlays = mac?.playing == true
    val isSameBook = openBook != null && mac?.book == openBook

    // Without the permission the transfer works, only the notification stays hidden.
    val askPermission = rememberLauncherForActivityResult(RequestPermission()) { model.handOver() }
    fun handOver() {
        if (context.checkSelfPermission(POST_NOTIFICATIONS) == PERMISSION_GRANTED) model.handOver()
        else askPermission.launch(POST_NOTIFICATIONS)
    }

    Column(Modifier.padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            when {
                view.progress == Progress.ASKING -> Button({ model.tapped() }) { Text(stringResource(R.string.take_over)) }
                !plays && macPlays ->
                    Button({ model.takeOver() }, enabled = isSameBook && view.progress == null) { Text(stringResource(R.string.take_over)) }
                else -> Button(::handOver, enabled = plays && openBook != null && view.progress == null && !state.busy && !state.waking) {
                    Text(stringResource(if (state.connected) R.string.hand_over else R.string.wake_and_hand_over))
                }
            }
            val isCancellable = state.waking || when (view.progress) {
                Progress.PREPARING, Progress.WAITING_FOR_TAP, Progress.TAKING, Progress.STARTING_HERE, Progress.ASKING -> true
                Progress.STARTING_THERE, Progress.UNRESOLVED, null -> false
            }
            if (isCancellable) OutlinedButton({ model.cancelTransfer() }) { Text(stringResource(R.string.cancel)) }
        }
        val status = when (view.progress) {
            Progress.PREPARING -> R.string.transfer_preparing
            Progress.WAITING_FOR_TAP -> R.string.transfer_waiting
            Progress.STARTING_THERE -> R.string.transfer_starting_there
            Progress.UNRESOLVED -> R.string.transfer_unresolved
            Progress.TAKING -> R.string.transfer_taking
            Progress.STARTING_HERE -> R.string.transfer_starting_here
            Progress.ASKING -> R.string.takeover_text
            null -> when {
                state.waking -> R.string.transfer_waking
                macPlays -> if (isSameBook) R.string.transfer_mac_plays else R.string.transfer_mac_plays_other
                !plays -> R.string.transfer_idle
                state.connected -> R.string.transfer_ready
                else -> R.string.transfer_offline
            }
        }
        Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
        view.notice?.takeIf { view.progress == null }?.let {
            val ok = it == Notice.StartedThere || it == Notice.StartedHere || it == Notice.PausedForMac
            Text(text(it), color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun text(notice: Notice): String {
    fun why(reason: SyncRefusal?) = when (reason) {
        null -> null
        SyncRefusal.GRANT_EXPIRED -> R.string.refused_too_late
        else -> refusalText(reason)
    }

    @Composable
    fun with(text: Int, reason: Int?) = listOfNotNull(reason, text).map { stringResource(it) }.joinToString(" ")
    return when (notice) {
        Notice.StartedThere -> stringResource(R.string.transfer_started_there)
        Notice.StartedHere -> stringResource(R.string.transfer_started_here)
        Notice.PausedForMac -> stringResource(R.string.transfer_paused_for_mac)
        is Notice.Refused -> with(R.string.transfer_phone_plays_on, why(notice.reason) ?: R.string.transfer_refused)
        Notice.NoAnswer -> stringResource(R.string.transfer_no_answer)
        Notice.Disconnected -> stringResource(R.string.transfer_disconnected)
        is Notice.Resumed -> with(R.string.transfer_resumed, why(notice.reason))
        is Notice.NotStarted -> with(R.string.transfer_not_started, why(notice.reason))
        Notice.Interrupted -> stringResource(R.string.transfer_interrupted)
        Notice.Storage -> stringResource(R.string.transfer_storage)
        is Notice.FailedHere -> with(R.string.transfer_failed_here, notice.reason?.let(::ownRefusalText))
        is Notice.NotReleased -> with(R.string.transfer_not_released, why(notice.reason))
    }
}

private fun ownRefusalText(reason: SyncRefusal) = when (reason) {
    SyncRefusal.FILE_UNAVAILABLE -> R.string.own_file_unavailable
    SyncRefusal.AUDIO_BUSY -> R.string.own_audio_busy
    SyncRefusal.CONFLICT -> R.string.refused_conflict
    SyncRefusal.BUSY -> R.string.refused_busy
    SyncRefusal.GRANT_EXPIRED -> R.string.own_too_late
    SyncRefusal.GRANT_VOID -> R.string.own_changed
    else -> R.string.own_try_again
}
