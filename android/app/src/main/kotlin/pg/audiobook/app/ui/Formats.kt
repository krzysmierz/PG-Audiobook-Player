package pg.audiobook.app.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import java.text.NumberFormat
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import pg.audiobook.app.R
import pg.audiobook.domain.Book
import pg.audiobook.domain.TrackPosition
import pg.audiobook.domain.bookEnd
import pg.audiobook.domain.globalPosition

val polish: Locale = Locale.forLanguageTag("pl")

fun clock(ms: Long): String {
    val seconds = ms / 1000
    val short = "%02d:%02d".format(seconds / 60 % 60, seconds % 60)
    return if (seconds >= 3600) "${seconds / 3600}:$short" else short
}

/** Rounded up to a minute, for the time still to listen. */
@Composable
fun duration(ms: Long): String {
    val minutes = ceil(ms / 60_000.0).toInt()
    return if (minutes >= 60) stringResource(R.string.hours_minutes, minutes / 60, minutes % 60) else stringResource(R.string.minutes, minutes)
}

private val rates = NumberFormat.getInstance(polish).apply {
    minimumFractionDigits = 1
    maximumFractionDigits = 2
}

@Composable
fun rate(percent: Int): String = stringResource(R.string.rate, rates.format(percent / 100.0))

private val dates = DateTimeFormatter.ofPattern("d MMMM, H:mm", polish)

fun date(ms: Long): String = dates.format(Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()))

/** Time in the book, or the file and the time in it while a length is missing. */
@Composable
fun placeText(book: Book, durationsMs: List<Long?>, place: TrackPosition): String =
    globalPosition(durationsMs, place)?.takeIf { null !in durationsMs }?.let(::clock)
        ?: "${stringResource(R.string.file_place, place.track + 1, book.tracks.size)} · ${clock(place.offsetMs)}"

/** Null while a length is missing. */
fun percentText(durationsMs: List<Long?>, place: TrackPosition): String? {
    val length = bookEnd(durationsMs) ?: return null
    return globalPosition(durationsMs, place)?.let { "${100 * it / maxOf(1, length)}%" }
}

@Composable
fun filesText(count: Int) = pluralStringResource(R.plurals.files, count, count)

@Composable
fun booksText(count: Int) = pluralStringResource(R.plurals.books, count, count)
