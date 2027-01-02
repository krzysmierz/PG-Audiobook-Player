package pg.audiobook.app.ui

import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.PointerEventTimeoutCancellationException
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import pg.audiobook.app.R
import pg.audiobook.domain.Book
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.distanceMs
import pg.audiobook.domain.globalPosition
import pg.audiobook.domain.skipTarget
import pg.audiobook.domain.trackPosition
import pg.audiobook.media.BookPlayer
import pg.audiobook.media.PlayerState

private const val WORTH_RETURNING_MS = 60_000
private val THUMB = 14.dp

/** Follows the player only while the screen is visible and the book plays. */
@Composable
fun rememberPlace(player: BookPlayer, state: PlayerState): TrackPosition {
    val id = state.book?.id
    val shown = remember(id) { mutableStateOf(player.place) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(player, id, state.listening, state.isPlaying) {
        owner.repeatOnLifecycle(Lifecycle.State.STARTED) {
            shown.value = player.place
            while (state.isPlaying) {
                delay(500)
                shown.value = player.place
            }
        }
    }
    return shown.value
}

@Composable
fun PlayerPage(navigation: Navigation, state: PlayerState) {
    val book = state.book
    if (book == null) {
        Column(Modifier.fillMaxSize().padding(20.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            PgIcon(R.drawable.ic_headphones, 40.dp, palette.sub)
            Paragraph(stringResource(R.string.no_book))
            PrimaryButton(stringResource(R.string.open_library)) { navigation.page = Page.LIBRARY }
        }
        return
    }
    val player = navigation.player
    val settings by navigation.model.settings.collectAsStateWithLifecycle()
    val showsCover by navigation.model.local.showsCovers.collectAsStateWithLifecycle()
    val current = rememberPlace(player, state)
    var preview by remember(book.id) { mutableStateOf<TrackPosition?>(null) }
    val place = (preview ?: current).takeIf { it.track in book.tracks.indices } ?: return
    val durations = player.durationsMs
    val percent = state.listening?.ratePercent ?: 100

    val head = @Composable { coverSize: Dp ->
        if (showsCover) {
            Spacer(Modifier.height(12.dp))
            Cover(book.coverHash, book.title, coverSize)
        }
        Column(
            Modifier.padding(top = 12.dp, bottom = 8.dp).clip(RoundedCornerShape(8.dp))
                .clickable(onClickLabel = stringResource(R.string.book_details)) { navigation.dialog = Dialog.Details(book.id) }
                .padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(book.title, color = palette.ink, fontSize = 28.sp, lineHeight = 34.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center, maxLines = 3)
            book.author?.let { Text(it, color = palette.sub, fontSize = 16.sp, textAlign = TextAlign.Center) }
        }
    }
    val controls = @Composable {
        val part = part(book, durations, place)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp))
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.chapters)) { navigation.page = Page.CHAPTERS },
                Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
            ) {
                PgIcon(R.drawable.ic_list_music)
                OneLine(part.name, color = palette.ink, size = 15, weight = FontWeight.Medium)
            }
            val shape = RoundedCornerShape(8.dp)
            Box(
                Modifier.widthIn(min = 64.dp).heightIn(min = 40.dp).clip(shape).background(palette.panel).border(1.dp, palette.line, shape)
                    .clickable(role = Role.Button, onClickLabel = stringResource(R.string.speed)) { navigation.dialog = Dialog.Speed },
                Alignment.Center,
            ) { Text(rate(percent), color = palette.ink, fontSize = 14.sp) }
        }
        Timeline(stringResource(R.string.chapter), distanceMs(part.from, place, durations) ?: 0, part.lengthMs, isPreview = preview != null) { ms ->
            navigation.jump(if (ms == 0L) part.from else skipTarget(durations, part.from, ms) ?: part.from)
        }
        Transport(navigation, state, settings.skipBackMs, settings.skipForwardMs, durations) { preview = it }
        val length = pg.audiobook.domain.bookEnd(durations)
        val global = globalPosition(durations, place)
        Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            Text(stringResource(R.string.whole_book), color = palette.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(
                if (length == null || global == null) stringResource(R.string.length_unknown)
                else stringResource(R.string.left, duration(maxOf(0, length - global) * 100 / percent)),
                color = palette.sub, fontSize = 13.sp,
            )
        }
        if (length == null || global == null) {
            val importing by navigation.model.importing.collectAsStateWithLifecycle()
            Note(stringResource(if (importing?.isRunning == true) R.string.length_pending else R.string.length_missing))
        } else {
            WholeBook(navigation, state, book, durations, global, length, isPreview = preview != null)
        }
    }
    val column = Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) {
            // On its side the phone has no room for the cover above the buttons.
            val coverSize = (maxHeight - 120.dp).coerceIn(80.dp, 244.dp)
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(2f).padding(start = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) { head(coverSize) }
                Column(column.weight(3f), Arrangement.Center, Alignment.CenterHorizontally) {
                    controls()
                    MacRow(navigation)
                }
            }
        } else {
            Column(column, horizontalAlignment = Alignment.CenterHorizontally) {
                head(244.dp)
                controls()
                MacRow(navigation)
                Spacer(Modifier.height(24.dp))
            }
        }
    }
}

@Composable
private fun WholeBook(
    navigation: Navigation, state: PlayerState, book: Book, durations: List<Long?>, global: Long, length: Long, isPreview: Boolean,
) {
    val furthest = state.listening?.furthest?.let { globalPosition(durations, it) } ?: 0
    val marks = remember(book, durations) { book.chapterStarts.drop(1).mapNotNull { globalPosition(durations, it) }.map { it.toFloat() / length } }
    Timeline(
        stringResource(R.string.whole_book), global, length, marks, (furthest.toFloat() / length).takeIf { furthest > global || state.needsConfirmation },
        isPreview,
        middle = {
            when {
                state.needsConfirmation -> LinkButton(stringResource(R.string.accept_progress)) { navigation.dialog = Dialog.Accept }
                furthest - global > WORTH_RETURNING_MS -> LinkButton(stringResource(R.string.back_to, clock(furthest))) {
                    state.listening?.furthest?.let(navigation::jumpNow)
                }
            }
        },
    ) { ms -> trackPosition(durations, ms)?.let(navigation::jump) }
}

/** The chapter at a place, or the file while the lengths needed for the chapter are missing. */
private class Part(val name: String, val from: TrackPosition, val lengthMs: Long?)

@Composable
private fun part(book: Book, durations: List<Long?>, place: TrackPosition): Part {
    val index = book.chapterIndex(place)
    val from = index?.let { book.chapterStarts[it] } ?: TrackPosition.START
    val next = book.chapterStarts.getOrNull((index ?: -1) + 1)
    val length = if (next != null) distanceMs(from, next, durations)
    else durations.last()?.let { distanceMs(from, TrackPosition(durations.lastIndex, it), durations) }
    if (length == null || distanceMs(from, place, durations) == null) {
        return Part(stringResource(R.string.file_place, place.track + 1, book.tracks.size), TrackPosition(place.track, 0), durations[place.track])
    }
    return Part(index?.let { "${it + 1}. ${book.chapters[it].title}" } ?: book.title, from, length)
}

/** The slider leaves half of its thumb free on both sides. The rail should be as wide as the texts. */
private fun Modifier.reachEdges() = layout { measurable, constraints ->
    val extra = THUMB.roundToPx()
    val placeable = measurable.measure(constraints.offset(horizontal = extra))
    layout(placeable.width - extra, placeable.height) { placeable.place(-extra / 2, 0) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Timeline(
    label: String, valueMs: Long, lengthMs: Long?, marks: List<Float> = emptyList(), furthest: Float? = null, isPreview: Boolean = false,
    middle: @Composable () -> Unit = {}, onChange: (Long) -> Unit,
) {
    val length = lengthMs?.takeIf { it > 0 }
    var dragged by remember { mutableStateOf<Float?>(null) }
    val share = dragged ?: if (length == null) 0f else (valueMs.toFloat() / length).coerceIn(0f, 1f)
    // The decoder can end a few milliseconds after the measured length.
    val shownMs = dragged?.let { (it * (length ?: 0)).toLong() } ?: minOf(valueMs, length ?: Long.MAX_VALUE)
    val colors = palette
    val time = clock(shownMs)
    val slider = remember { SliderState() }
    SideEffect { slider.value = share }
    Slider(
        state = slider, onValueChange = { dragged = it }, enabled = length != null,
        onValueChangeFinished = {
            dragged?.let { onChange((it * (length ?: 0)).toLong()) }
            dragged = null
        },
        modifier = Modifier.fillMaxWidth().reachEdges().height(36.dp).semantics {
            contentDescription = label
            stateDescription = time
        },
        thumb = { Box(Modifier.size(THUMB).background(colors.accent, CircleShape)) },
        track = {
            Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                val round = CornerRadius(size.height / 2)
                drawRoundRect(colors.track, cornerRadius = round)
                drawRoundRect(colors.accent, size = Size(size.width * share, size.height), cornerRadius = round)
                marks.forEach { drawRect(colors.bg, Offset(size.width * it, 0f), Size(2.dp.toPx(), size.height)) }
                furthest?.let { drawRect(colors.accent, Offset(size.width * it, -3.dp.toPx()), Size(2.dp.toPx(), size.height + 6.dp.toPx())) }
            }
        },
    )
    Row(Modifier.fillMaxWidth().heightIn(min = 20.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        val isMoving = dragged != null || isPreview
        Text(time, color = if (isMoving) palette.accent else palette.sub, fontSize = 13.sp, fontWeight = if (isMoving) FontWeight.SemiBold else null)
        middle()
        Text(length?.let(::clock) ?: "–", color = palette.sub, fontSize = 13.sp)
    }
}

@Composable
private fun Transport(
    navigation: Navigation, state: PlayerState, backMs: Long, forwardMs: Long, durations: List<Long?>, onPreview: (TrackPosition?) -> Unit,
) {
    val player = navigation.player
    val context = LocalContext.current
    val last = stringResource(R.string.last_chapter)
    Row(Modifier.widthIn(max = 400.dp).fillMaxWidth().padding(vertical = 16.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        IconButton(R.drawable.ic_skip_back, stringResource(R.string.previous_chapter), player::previousChapter, iconSize = 24.dp)
        SkipButton(R.drawable.ic_rotate_ccw, R.string.skip_back, backMs, -1, player, durations, onPreview)
        IconButton(
            if (state.isPlaying) R.drawable.ic_pause else R.drawable.ic_play, stringResource(if (state.isPlaying) R.string.pause else R.string.play),
            navigation::togglePlay, size = 72.dp, iconSize = 32.dp, tint = palette.onAccent, background = palette.accent,
        )
        SkipButton(R.drawable.ic_rotate_cw, R.string.skip_forward, forwardMs, 1, player, durations, onPreview)
        IconButton(
            R.drawable.ic_skip_forward, stringResource(R.string.next_chapter),
            { if (!player.nextChapter()) Toast.makeText(context, last, Toast.LENGTH_SHORT).show() }, iconSize = 24.dp,
        )
    }
}

/** A tap skips once. Holding runs through the book faster and faster and shows the place, and releasing goes there. */
@Composable
private fun SkipButton(
    icon: Int, label: Int, stepMs: Long, direction: Int, player: BookPlayer, durations: List<Long?>, onPreview: (TrackPosition?) -> Unit,
) {
    var isHeld by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<TrackPosition?>(null) }
    val known by rememberUpdatedState(durations)
    val holdAfter = LocalViewConfiguration.current.longPressTimeoutMillis
    LaunchedEffect(isHeld) {
        if (!isHeld) return@LaunchedEffect
        var step = 0
        while (true) {
            val from = target ?: player.place
            target = skipTarget(known, from, direction * stepMs * (1 + step / 8)) ?: from
            onPreview(target)
            step++
            delay(200)
        }
    }
    val name = stringResource(label, stepMs / 1000)
    val hold = stringResource(R.string.hold_to_seek)
    val skip = { player.skip(direction * stepMs) }
    Box(
        Modifier.size(56.dp).clip(CircleShape).background(if (isHeld) palette.tint else palette.bg)
            .pointerInput(stepMs) {
                awaitEachGesture {
                    awaitFirstDown()
                    try {
                        if (withTimeout(holdAfter) { waitForUpOrCancellation() } != null) skip()
                    } catch (e: PointerEventTimeoutCancellationException) {
                        isHeld = true
                        val isReleased = waitForUpOrCancellation() != null
                        isHeld = false
                        target?.takeIf { isReleased }?.let(player::jump)
                        target = null
                        onPreview(null)
                    }
                }
            }
            .clearAndSetSemantics {
                contentDescription = name
                stateDescription = hold
                role = Role.Button
                onClick {
                    skip()
                    true
                }
            },
        Alignment.Center,
    ) {
        PgIcon(icon, 32.dp)
        Text("${stepMs / 1000}", Modifier.padding(top = 1.dp), palette.ink, fontSize = if (stepMs >= 100_000) 9.sp else 11.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
fun ChaptersPage(navigation: Navigation, state: PlayerState) {
    val book = state.book ?: return
    val current = book.chapterIndex(rememberPlace(navigation.player, state)) ?: -1
    val durations = navigation.player.durationsMs
    val list = rememberLazyListState(maxOf(0, current - 3))
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 20.dp), list) {
        itemsIndexed(book.chapters) { index, chapter ->
            val isCurrent = index == current
            val ink = if (isCurrent) palette.accent else palette.ink
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(if (isCurrent) palette.tint else palette.bg)
                    .clickable { navigation.jump(chapter.place) }.padding(8.dp, 16.dp),
                Arrangement.spacedBy(12.dp), Alignment.CenterVertically,
            ) {
                Box(Modifier.widthIn(min = 24.dp), Alignment.Center) {
                    if (isCurrent) PgIcon(R.drawable.ic_audio_lines, 16.dp, ink) else Text("${index + 1}", color = palette.sub, fontSize = 13.sp)
                }
                OneLine(chapter.title, Modifier.weight(1f), ink, 15, FontWeight.Medium)
                val next = book.chapterStarts.getOrNull(index + 1)
                val length = if (next != null) distanceMs(chapter.place, next, durations)
                else durations.last()?.let { distanceMs(chapter.place, TrackPosition(durations.lastIndex, it), durations) }
                Text(length?.let(::clock) ?: "–", color = if (isCurrent) ink else palette.sub, fontSize = 13.sp)
            }
            HorizontalDivider(color = palette.line)
        }
    }
}
