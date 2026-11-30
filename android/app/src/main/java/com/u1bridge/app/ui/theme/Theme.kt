package com.u1bridge.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import com.u1bridge.app.jobs.Tone

/** Status colours from the approved mockup (ok / warn / bad + their soft backgrounds). */
@Immutable
data class StatusColors(
    val ok: Color, val okSoft: Color,
    val warn: Color, val warnSoft: Color,
    val bad: Color, val badSoft: Color,
    val info: Color, val infoSoft: Color,
    val idle: Color, val idleSoft: Color,
) {
    fun fg(t: Tone) = when (t) { Tone.OK -> ok; Tone.WARN -> warn; Tone.BAD -> bad; Tone.INFO -> info; Tone.IDLE -> idle }
    fun bg(t: Tone) = when (t) { Tone.OK -> okSoft; Tone.WARN -> warnSoft; Tone.BAD -> badSoft; Tone.INFO -> infoSoft; Tone.IDLE -> idleSoft }
}

private val LightStatus = StatusColors(
    ok = Color(0xFF2E7D4F), okSoft = Color(0xFFDDF0E4),
    warn = Color(0xFF9A6200), warnSoft = Color(0xFFF8EBCF),
    bad = Color(0xFFB3261E), badSoft = Color(0xFFF7DEDC),
    info = Color(0xFF0B6E6A), infoSoft = Color(0xFFD5ECEA),
    idle = Color(0xFF5D6B65), idleSoft = Color(0xFFE6EAE8),
)

private val DarkStatus = StatusColors(
    ok = Color(0xFF7ACB98), okSoft = Color(0xFF183324),
    warn = Color(0xFFE9B65A), warnSoft = Color(0xFF3A2D12),
    bad = Color(0xFFF2918A), badSoft = Color(0xFF3D1C1A),
    info = Color(0xFF5CC4BC), infoSoft = Color(0xFF163A37),
    idle = Color(0xFF97A59F), idleSoft = Color(0xFF243029),
)

private val LightColors: ColorScheme = lightColorScheme(
    primary = Color(0xFF0B6E6A), onPrimary = Color.White,
    primaryContainer = Color(0xFFD5ECEA), onPrimaryContainer = Color(0xFF00201E),
    secondary = Color(0xFF4A6360), onSecondary = Color.White,
    secondaryContainer = Color(0xFFCCE8E4), onSecondaryContainer = Color(0xFF051F1D),
    background = Color(0xFFF7F8F7), onBackground = Color(0xFF16201C),
    surface = Color(0xFFF7F8F7), onSurface = Color(0xFF16201C),
    surfaceVariant = Color(0xFFDCE1DE), onSurfaceVariant = Color(0xFF5D6B65),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color.White,
    surfaceContainer = Color(0xFFEFF2F0), surfaceContainerHigh = Color(0xFFE9ECEA),
    surfaceContainerHighest = Color(0xFFE2E6E4),
    outline = Color(0xFFB5BFBA), outlineVariant = Color(0xFFD3DAD6),
    error = Color(0xFFB3261E), onError = Color.White,
)

private val DarkColors: ColorScheme = darkColorScheme(
    primary = Color(0xFF5CC4BC), onPrimary = Color(0xFF06201E),
    primaryContainer = Color(0xFF163A37), onPrimaryContainer = Color(0xFFB6EDE7),
    secondary = Color(0xFFB0CCC8), onSecondary = Color(0xFF1B3532),
    secondaryContainer = Color(0xFF324B48), onSecondaryContainer = Color(0xFFCCE8E4),
    background = Color(0xFF121916), onBackground = Color(0xFFE4EAE7),
    surface = Color(0xFF121916), onSurface = Color(0xFFE4EAE7),
    surfaceVariant = Color(0xFF2B3632), onSurfaceVariant = Color(0xFF97A59F),
    surfaceContainerLowest = Color(0xFF0E1412), surfaceContainerLow = Color(0xFF1B2420),
    surfaceContainer = Color(0xFF1B2420), surfaceContainerHigh = Color(0xFF222C28),
    surfaceContainerHighest = Color(0xFF2B3632),
    outline = Color(0xFF55625D), outlineVariant = Color(0xFF2B3632),
    error = Color(0xFFF2918A), onError = Color(0xFF3D1C1A),
)

val LocalStatusColors = staticCompositionLocalOf { LightStatus }

@Composable
fun U1Theme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalStatusColors provides if (dark) DarkStatus else LightStatus) {
        MaterialTheme(colorScheme = if (dark) DarkColors else LightColors, content = content)
    }
}
