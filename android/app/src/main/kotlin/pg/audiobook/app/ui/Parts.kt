package pg.audiobook.app.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import pg.audiobook.app.R
import pg.audiobook.app.appModel

@Composable
fun PgIcon(@DrawableRes icon: Int, size: Dp = 20.dp, tint: Color = palette.ink, description: String? = null) =
    Icon(painterResource(icon), description, Modifier.size(size), tint)

@Composable
fun IconButton(
    @DrawableRes icon: Int, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 48.dp, iconSize: Dp = 20.dp,
    tint: Color = palette.ink, background: Color = Color.Transparent,
) = Box(
    modifier.size(size).clip(CircleShape).background(background).clickable(onClickLabel = label, role = Role.Button, onClick = onClick),
    contentAlignment = Alignment.Center,
) { PgIcon(icon, iconSize, tint, label) }

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit) = WideButton(text, palette.accent, palette.onAccent, null, onClick)

@Composable
fun SecondaryButton(text: String, isDanger: Boolean = false, onClick: () -> Unit) =
    WideButton(text, palette.panel, if (isDanger) palette.warn else palette.ink, palette.line, onClick)

@Composable
private fun WideButton(text: String, background: Color, ink: Color, border: Color?, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        Modifier.padding(top = 12.dp).fillMaxWidth().heightIn(min = 48.dp).clip(shape).background(background)
            .then(if (border != null) Modifier.border(1.dp, border, shape) else Modifier)
            .clickable(role = Role.Button, onClick = onClick).padding(12.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = ink, fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center) }
}

@Composable
fun LinkButton(text: String, modifier: Modifier = Modifier, color: Color = palette.accent, onClick: () -> Unit) = Box(
    modifier.heightIn(min = 48.dp).clip(RoundedCornerShape(8.dp)).clickable(role = Role.Button, onClick = onClick),
    contentAlignment = Alignment.Center,
) { Text(text, color = color, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1) }

@Composable
fun Heading(text: String) = Text(
    text, Modifier.padding(top = 20.dp, bottom = 4.dp).semantics { heading() }, color = palette.sub, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
)

@Composable
fun Note(text: String, isWarning: Boolean = false) =
    Text(text, Modifier.padding(top = 12.dp), color = if (isWarning) palette.warn else palette.sub, fontSize = 13.sp, lineHeight = 18.sp)

@Composable
fun Paragraph(text: String, isWarning: Boolean = false) =
    Text(text, Modifier.padding(top = 12.dp, bottom = 8.dp), color = if (isWarning) palette.warn else palette.sub, fontSize = 15.sp, lineHeight = 22.sp)

@Composable
private fun Line(modifier: Modifier, content: @Composable RowScope.() -> Unit) = Column(modifier) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(vertical = 8.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically, content,
    )
    HorizontalDivider(color = palette.line)
}

/** A name with its value. */
@Composable
fun Fact(name: String, value: String) = Column {
    Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), Arrangement.spacedBy(12.dp)) {
        Text(name, color = palette.sub, fontSize = 14.sp)
        Text(value, Modifier.weight(1f), palette.ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.End)
    }
    HorizontalDivider(color = palette.line)
}

@Composable
fun SettingRow(name: String, value: String = "", onClick: () -> Unit) = Line(Modifier.clickable(role = Role.Button, onClick = onClick)) {
    Text(name, Modifier.weight(1f), palette.ink, fontSize = 15.sp)
    Text(value, color = palette.sub, fontSize = 15.sp)
    PgIcon(R.drawable.ic_chevron_right, 16.dp, palette.sub)
}

@Composable
fun SwitchRow(name: String, isOn: Boolean, onChange: (Boolean) -> Unit) =
    Line(Modifier.clickable(role = Role.Switch) { onChange(!isOn) }) {
        Text(name, Modifier.weight(1f), palette.ink, fontSize = 15.sp)
        Switch(isOn, onChange)
    }

/** Shows the current choice and opens the list of the others. */
@Composable
fun <T> ChoiceRow(name: String, options: List<Pair<T, String>>, current: T, onChange: (T) -> Unit) {
    var isOpen by remember { mutableStateOf(false) }
    Line(Modifier.clickable(role = Role.DropdownList) { isOpen = true }) {
        Text(name, Modifier.weight(1f), palette.ink, fontSize = 15.sp)
        Box {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(options.firstOrNull { it.first == current }?.second.orEmpty(), color = palette.sub, fontSize = 15.sp)
                PgIcon(R.drawable.ic_chevron_down, 16.dp, palette.sub)
            }
            Options(isOpen, options, { isOpen = false }, onChange)
        }
    }
}

@Composable
fun <T> Options(isOpen: Boolean, options: List<Pair<T, String>>, onClose: () -> Unit, onChange: (T) -> Unit) =
    DropdownMenu(isOpen, onClose, containerColor = palette.panel) {
        options.forEach { (value, label) ->
            DropdownMenuItem({ Text(label, color = palette.ink) }, {
                onClose()
                onChange(value)
            })
        }
    }

@Composable
fun Choice(name: String, text: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    Column(
        Modifier.padding(top = 12.dp).fillMaxWidth().clip(shape).background(palette.panel).border(1.dp, palette.line, shape)
            .clickable(role = Role.Button, onClick = onClick).padding(16.dp, 12.dp),
    ) {
        Text(name, color = palette.ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        if (text.isNotEmpty()) Text(text, color = palette.sub, fontSize = 13.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Sheet(title: String, onClose: () -> Unit, onBack: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) =
    ModalBottomSheet(onClose, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = palette.bg, dragHandle = null) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(20.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onBack != null) IconButton(R.drawable.ic_arrow_left, stringResource(R.string.back), onBack)
                Text(title, Modifier.weight(1f).semantics { heading() }, palette.ink, fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.SemiBold)
                IconButton(R.drawable.ic_x, stringResource(R.string.close), onClose)
            }
            content()
        }
    }

@Composable
fun ProgressLine(share: Float, modifier: Modifier = Modifier) = Box(
    modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp).heightIn(min = 4.dp, max = 4.dp).clip(CircleShape).background(palette.track),
) { Box(Modifier.fillMaxWidth(share.coerceIn(0f, 1f)).heightIn(min = 4.dp).background(palette.accent)) }

/** Decoded pictures of the lists. The key is the hash with the size. */
private val pictures = LruCache<String, ImageBitmap>(64)

@Composable
fun Cover(hash: String?, title: String, size: Dp, modifier: Modifier = Modifier) {
    val model = LocalContext.current.appModel
    val pixels = with(androidx.compose.ui.platform.LocalDensity.current) { size.roundToPx() }
    val key = "$hash/$pixels"
    val picture by produceState(pictures[key], key) {
        // The state still holds the picture of the previous book.
        value = pictures[key]
        if (hash != null && value == null) {
            value = model.cover(hash)?.let { withContext(Dispatchers.Default) { decode(it, pixels) } }?.also { pictures.put(key, it) }
        }
    }
    val shape = RoundedCornerShape(if (size > 100.dp) 8.dp else 6.dp)
    Box(modifier.size(size).clip(shape).background(palette.panel).border(1.dp, palette.line, shape), Alignment.Center) {
        picture?.let { Image(it, stringResource(R.string.cover_of, title), Modifier.size(size), contentScale = ContentScale.Crop) }
            ?: PgIcon(R.drawable.ic_book, size / 3, palette.sub)
    }
}

private fun decode(jpeg: ByteArray, pixels: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
    val sample = Integer.highestOneBit(maxOf(1, minOf(bounds.outWidth, bounds.outHeight) / pixels))
    return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}

@Composable
fun OneLine(text: String, modifier: Modifier = Modifier, color: Color = palette.sub, size: Int = 14, weight: FontWeight = FontWeight.Normal) =
    Text(text, modifier, color, fontSize = size.sp, fontWeight = weight, maxLines = 1, overflow = TextOverflow.Ellipsis)
