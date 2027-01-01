package pg.audiobook.app.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.sp
import pg.audiobook.app.Theme

/** The colors of the accepted mockup. */
@Immutable
class Palette(
    val ink: Color, val sub: Color, val line: Color, val bg: Color, val panel: Color, val accent: Color, val tint: Color, val onAccent: Color,
    val track: Color, val warn: Color,
)

private val light = Palette(
    ink = Color(0xFF17202E), sub = Color(0xFF5E6876), line = Color(0xFFDDE1E6), bg = Color(0xFFFCFCFC), panel = Color(0xFFF3F4F6),
    accent = Color(0xFF2456B8), tint = Color(0xFFE6EEFE), onAccent = Color.White, track = Color(0xFFD4D9E1), warn = Color(0xFFA34015),
)
private val dark = Palette(
    ink = Color(0xFFF2F3F5), sub = Color(0xFFB1BAC8), line = Color(0xFF363B44), bg = Color(0xFF16191D), panel = Color(0xFF1F2329),
    accent = Color(0xFFA6C5FF), tint = Color(0xFF213659), onAccent = Color(0xFF102447), track = Color(0xFF454D58), warn = Color(0xFFFFBA8D),
)

private val typography = Typography().run { copy(bodyLarge = bodyLarge.copy(letterSpacing = 0.sp)) }
private val localPalette = staticCompositionLocalOf { light }
val palette: Palette @Composable get() = localPalette.current

@Composable
fun PgTheme(theme: Theme, content: @Composable () -> Unit) {
    val isDark = isDark(theme)
    val colors = if (isDark) dark else light
    val scheme = (if (isDark) darkColorScheme() else lightColorScheme()).copy(
        primary = colors.accent, onPrimary = colors.onAccent, background = colors.bg, onBackground = colors.ink, surface = colors.bg,
        onSurface = colors.ink, onSurfaceVariant = colors.sub, surfaceContainer = colors.panel, surfaceContainerLow = colors.bg,
        surfaceContainerHigh = colors.panel, surfaceContainerHighest = colors.panel, secondaryContainer = colors.tint,
        onSecondaryContainer = colors.accent, outline = colors.sub, outlineVariant = colors.line, error = colors.warn,
    )
    CompositionLocalProvider(localPalette provides colors) {
        MaterialTheme(scheme, typography = typography, content = content)
    }
}

@Composable
fun isDark(theme: Theme) = when (theme) {
    Theme.SYSTEM -> isSystemInDarkTheme()
    Theme.LIGHT -> false
    Theme.DARK -> true
}
