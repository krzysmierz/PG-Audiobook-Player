package pg.audiobook.poc

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.globalPosition

class MainActivity : ComponentActivity() {
    private var controller by mutableStateOf<MediaController?>(null)
    private val mac by lazy { MacModel.get(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) takeTouch(intent)
        setContent {
            LaunchedEffect(Unit) {
                val token = SessionToken(this@MainActivity, ComponentName(this@MainActivity, PlaybackService::class.java))
                controller = MediaController.Builder(this@MainActivity, token).buildAsync().await()
            }
            MaterialTheme(if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.verticalScroll(rememberScrollState()).safeDrawingPadding()) {
                        controller?.let { PlayerScreen(it) }
                        TransferSection(mac)
                        HorizontalDivider()
                        MacSection(mac)
                        SyncSection(mac)
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeTouch(intent)
    }

    /** A touch that comes too late only opens the player. */
    private fun takeTouch(intent: Intent) {
        intent.getStringExtra(TakeoverNotification.TRANSFER)?.let(mac::tapped)
    }

    override fun onStart() {
        super.onStart()
        mac.appShown()
    }

    override fun onStop() {
        if (!isChangingConfigurations) mac.appHidden()
        super.onStop()
    }

    override fun onDestroy() {
        controller?.release()
        super.onDestroy()
    }
}

private data class PlayerState(
    val title: String,
    val position: TrackPosition,
    val count: Int,
    val globalMs: Long?,
    val playing: Boolean,
    val rate: Float,
    val error: String?,
    val storageProblem: StorageProblem?,
)

private fun MediaController.snapshot(position: TrackPosition = trackPosition) = PlayerState(
    title = mediaMetadata.title?.toString().orEmpty(),
    position = position,
    count = mediaItemCount,
    globalMs = globalPosition(trackDurationsMs, position),
    playing = playWhenReady && playbackState != Player.STATE_ENDED,
    rate = playbackParameters.speed,
    error = playerError?.errorCodeName,
    storageProblem = storageProblem,
)

private val rates = listOf(0.5f, 1f, 1.1f, 1.2f, 1.25f, 1.5f, 1.75f, 2f, 3f)

@Composable
private fun PlayerScreen(player: MediaController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var state by remember { mutableStateOf(player.snapshot()) }
    var empty by remember { mutableStateOf(false) }
    var opening by remember { mutableStateOf<Job?>(null) }

    LaunchedEffect(player) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                state = player.snapshot()
                delay(250)
            }
        }
    }

    fun open(read: suspend () -> List<SavedTrack>) {
        opening?.cancel()
        opening = scope.launch {
            val tracks = read()
            empty = tracks.isEmpty()
            if (tracks.isEmpty()) return@launch
            player.setMediaItems(tracks.map { it.toMediaItem() })
            player.prepare()
        }
    }

    val pickFolder = rememberLauncherForActivityResult(OpenDocumentTree()) { tree: Uri? ->
        if (tree != null) {
            context.contentResolver.takePersistableUriPermission(tree, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            open { readTree(context, tree) }
        }
    }

    Column(
        Modifier.padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton({ pickFolder.launch(null) }) { Text(stringResource(R.string.choose_folder)) }
            OutlinedButton({ open { context.getExternalFilesDir("samples")?.let { readFolder(context, it) }.orEmpty() } }) {
                Text(stringResource(R.string.load_samples))
            }
        }
        state.storageProblem?.let {
            val message = when (it) {
                StorageProblem.UNREADABLE -> R.string.storage_unreadable
                StorageProblem.NOT_SAVED -> R.string.storage_not_saved
            }
            Text(stringResource(message), color = MaterialTheme.colorScheme.error)
        }
        if (empty) Text(stringResource(R.string.no_audio), color = MaterialTheme.colorScheme.error)
        if (state.count == 0) {
            Text(stringResource(R.string.nothing_chosen))
            return@Column
        }
        Text(state.title, style = MaterialTheme.typography.titleMedium)
        Text(stringResource(R.string.file_of, state.position.track + 1, state.count))
        Text(stringResource(R.string.in_file, state.position.offsetMs.toString()))
        Text(stringResource(R.string.in_book, state.globalMs?.toString() ?: stringResource(R.string.unknown)))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(player::seekBack) { Text(stringResource(R.string.back_15)) }
            Button({ if (state.playing) player.pause() else player.play() }) {
                Text(stringResource(if (state.playing) R.string.pause else R.string.play))
            }
            OutlinedButton(player::seekForward) { Text(stringResource(R.string.forward_15)) }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            rates.forEach { rate ->
                FilterChip(state.rate == rate, { player.setPlaybackSpeed(rate) }, { Text("$rate×") })
            }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}
