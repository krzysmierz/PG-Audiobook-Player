package pg.audiobook.app

import android.content.ComponentName
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import pg.audiobook.app.ui.AddChoices
import pg.audiobook.app.ui.ChaptersPage
import pg.audiobook.app.ui.Choice
import pg.audiobook.app.ui.Cover
import pg.audiobook.app.ui.Dialog
import pg.audiobook.app.ui.FolderUse
import pg.audiobook.app.ui.IconButton
import pg.audiobook.app.ui.LibraryPage
import pg.audiobook.app.ui.LinkButton
import pg.audiobook.app.ui.MacQuestions
import pg.audiobook.app.ui.Navigation
import pg.audiobook.app.ui.OneLine
import pg.audiobook.app.ui.Page
import pg.audiobook.app.ui.Paragraph
import pg.audiobook.app.ui.PgIcon
import pg.audiobook.app.ui.PgTheme
import pg.audiobook.app.ui.PlayerPage
import pg.audiobook.app.ui.PlayerQuestions
import pg.audiobook.app.ui.PrimaryButton
import pg.audiobook.app.ui.SecondaryButton
import pg.audiobook.app.ui.SettingsPage
import pg.audiobook.app.ui.Sheet
import pg.audiobook.app.ui.Sheets
import pg.audiobook.app.ui.date
import pg.audiobook.app.ui.isDark
import pg.audiobook.app.ui.palette
import pg.audiobook.app.ui.polish
import pg.audiobook.app.ui.rememberCodeScanner
import pg.audiobook.app.ui.rememberPlace
import pg.audiobook.library.DatabaseProblem
import pg.audiobook.media.BookPlayer
import pg.audiobook.media.PlayerState

class MainActivity : ComponentActivity() {
    /** Keeps the playback service alive while the screen is visible. The screens talk to the player directly. */
    private var controller: ListenableFuture<MediaController>? = null

    /** The texts exist only in Polish, and another language of the phone would pick wrong plural forms. */
    override fun attachBaseContext(base: Context) = super.attachBaseContext(
        base.createConfigurationContext(Configuration(base.resources.configuration).apply { setLocale(polish) }),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { App(appModel) }
    }

    override fun onStart() {
        super.onStart()
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        appModel.isVisible.value = true
        appModel.startImport()
        appModel.backUpDaily()
        appModel.mac.appShown()
    }

    override fun onStop() {
        controller?.let(MediaController::releaseFuture)
        controller = null
        appModel.isVisible.value = false
        appModel.mac.appHidden()
        super.onStop()
    }
}

@Composable
fun App(model: AppModel) {
    val theme by model.local.theme.collectAsStateWithLifecycle()
    val startup by model.startup.collectAsStateWithLifecycle()
    val player by PlaybackService.player.collectAsStateWithLifecycle()
    val shelf by model.shelf.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val isDark = isDark(theme)
    // The camera covers the app, which ends a paused player and with it `Main`. The scanned code has to outlive both.
    val dialog = remember { mutableStateOf<Dialog?>(null) }
    val scanCode = rememberCodeScanner(model.mac) { dialog.value = it }
    SideEffect {
        (context as? ComponentActivity)?.window?.let { window ->
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = !isDark
                isAppearanceLightNavigationBars = !isDark
            }
        }
    }
    PgTheme(theme) {
        Box(Modifier.fillMaxSize().background(palette.bg).safeDrawingPadding()) {
            val running = player
            val shown = shelf
            when (val now = startup) {
                Startup.Opening -> Unit
                is Startup.Blocked -> BlockedPage(model, now)
                Startup.Ready -> if (running != null && shown != null) Main(model, running, shown, dialog, scanCode)
            }
        }
    }
}

@Composable
private fun Main(model: AppModel, player: BookPlayer, shelf: Shelf, dialog: MutableState<Dialog?>, scanCode: () -> Unit) {
    val scope = rememberCoroutineScope()
    // Turning the phone in the system screen creates this one anew.
    var use by rememberSaveable { mutableStateOf<FolderUse?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
        val chosen = use
        if (tree != null && chosen != null) chosen.movedSource?.let { model.move(it, tree) } ?: model.add(chosen.kind, tree)
        use = null
    }
    var saved by rememberSaveable { mutableStateOf(if (model.local.lastBook != null) Page.PLAYER else Page.LIBRARY) }
    val navigation = remember(player) {
        Navigation(model, player, scope, saved, dialog, scanCode) {
            use = it
            picker.launch(null)
        }
    }
    LaunchedEffect(navigation) { snapshotFlow { navigation.page }.collect { saved = it } }
    val state by player.state.collectAsStateWithLifecycle()
    val isNotSaved by model.store.isNotSaved.collectAsStateWithLifecycle()
    BackHandler(navigation.page != Page.LIBRARY) { navigation.back() }

    if (shelf.sources.isEmpty() && shelf.books.isEmpty()) {
        FirstPage(navigation)
    } else {
        Column(Modifier.fillMaxSize()) {
            Header(navigation, state)
            if (isNotSaved) StorageBanner { navigation.dialog = Dialog.Storage }
            Box(Modifier.weight(1f)) {
                when (navigation.page) {
                    Page.PLAYER -> PlayerPage(navigation, state)
                    Page.LIBRARY -> LibraryPage(navigation, state, shelf)
                    Page.CHAPTERS -> ChaptersPage(navigation, state)
                    Page.SETTINGS -> SettingsPage(navigation, state, shelf)
                }
            }
            if (navigation.page == Page.LIBRARY || navigation.page == Page.SETTINGS) SmallPlayer(navigation, state)
        }
    }
    Sheets(navigation, state, shelf)
    PlayerQuestions(navigation, state, shelf)
    MacQuestions(navigation, shelf)
}

@Composable
private fun Header(navigation: Navigation, state: PlayerState) = Row(
    Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically,
) {
    val title = when (navigation.page) {
        Page.PLAYER, Page.LIBRARY -> R.string.library
        Page.CHAPTERS -> R.string.chapters
        Page.SETTINGS -> R.string.settings
    }
    if (navigation.page == Page.LIBRARY) {
        Box(Modifier.padding(start = 12.dp))
    } else {
        IconButton(R.drawable.ic_arrow_left, stringResource(R.string.back), { navigation.back() }, iconSize = 22.dp)
    }
    Text(stringResource(title), Modifier.weight(1f), palette.ink, fontSize = 16.sp, fontWeight = FontWeight.Medium)
    if (navigation.page == Page.PLAYER) {
        state.book?.let { IconButton(R.drawable.ic_info, stringResource(R.string.book_details), { navigation.dialog = Dialog.Details(it.id) }) }
    }
    if (navigation.page != Page.SETTINGS) {
        IconButton(R.drawable.ic_settings_2, stringResource(R.string.settings), { navigation.page = Page.SETTINGS })
    }
}

@Composable
private fun StorageBanner(onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().background(palette.panel).padding(start = 20.dp, end = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
) {
    PgIcon(R.drawable.ic_circle_alert, 18.dp, palette.warn)
    Text(stringResource(R.string.storage_banner), Modifier.weight(1f), palette.warn, fontSize = 14.sp)
    LinkButton(stringResource(R.string.details), onClick = onClick)
}

@Composable
private fun SmallPlayer(navigation: Navigation, state: PlayerState) {
    val book = state.book ?: return
    val showsCover by navigation.model.local.showsCovers.collectAsStateWithLifecycle()
    val chapter = book.chapterIndex(rememberPlace(navigation.player, state))?.let { book.chapters[it].title } ?: book.author.orEmpty()
    Column(Modifier.background(palette.panel)) {
        HorizontalDivider(color = palette.line)
        Row(Modifier.fillMaxWidth().padding(16.dp, 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).clickable { navigation.page = Page.PLAYER }, Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
            ) {
                if (showsCover) Cover(book.coverHash, book.title, 44.dp)
                Column {
                    OneLine(book.title, color = palette.ink, size = 15, weight = FontWeight.SemiBold)
                    OneLine(chapter, size = 13)
                }
            }
            IconButton(
                if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, stringResource(if (state.isPlaying) R.string.pause else R.string.play),
                navigation::togglePlay, tint = palette.accent, background = palette.tint,
            )
        }
    }
}

@Composable
private fun FirstPage(navigation: Navigation) = Column(
    Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.Center, Alignment.CenterHorizontally,
) {
    PgIcon(R.drawable.ic_headphones, 40.dp, palette.accent)
    Text(
        stringResource(R.string.first_title), Modifier.padding(top = 16.dp), palette.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
        textAlign = TextAlign.Center,
    )
    Paragraph(stringResource(R.string.first_text))
    AddChoices(navigation)
}

/** The library cannot be opened. Nothing is chosen for the user, because every way out can lose something. */
@Composable
private fun BlockedPage(model: AppModel, blocked: Startup.Blocked) {
    var isEmptyAsked by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp), Arrangement.Center, Alignment.CenterHorizontally,
    ) {
        PgIcon(R.drawable.ic_circle_alert, 40.dp, palette.warn)
        Text(
            stringResource(R.string.blocked_title), Modifier.padding(top = 16.dp), palette.ink, fontSize = 22.sp, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
        )
        when (blocked.problem) {
            is DatabaseProblem.Damaged -> {
                Paragraph(stringResource(R.string.blocked_damaged))
                blocked.backups.firstOrNull()?.let { backup ->
                    val text = stringResource(R.string.blocked_copy_text, date(backup.atMs))
                    Choice(stringResource(R.string.blocked_copy), text) { model.restore(backup) }
                }
                Choice(stringResource(R.string.blocked_empty), stringResource(R.string.blocked_empty_text)) { isEmptyAsked = true }
            }
            is DatabaseProblem.Newer -> Paragraph(stringResource(R.string.blocked_newer))
            is DatabaseProblem.NotMigrated -> Paragraph(stringResource(R.string.blocked_migration))
            is DatabaseProblem.Unavailable -> {
                Paragraph(stringResource(R.string.blocked_unavailable))
                PrimaryButton(stringResource(R.string.try_again), model::retryOpening)
            }
        }
    }
    if (isEmptyAsked) {
        Sheet(stringResource(R.string.empty_title), { isEmptyAsked = false }) {
            Paragraph(stringResource(R.string.empty_text))
            PrimaryButton(stringResource(R.string.empty_ok), model::startEmpty)
            SecondaryButton(stringResource(R.string.cancel)) { isEmptyAsked = false }
        }
    }
}
