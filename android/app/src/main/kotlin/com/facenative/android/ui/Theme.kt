package com.facenative.android.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * Greens, reds and ambers come in two strengths: the plain one is dark enough to read as text on
 * its own background, and the `Fill` one is dark enough to carry white text.
 */
@Immutable
data class FnColors(
    val dark: Boolean,
    val background: Color,
    val surface: Color,
    val fill: Color,
    val separator: Color,
    val label: Color,
    val secondaryLabel: Color,
    val green: Color,
    val greenFill: Color,
    val blue: Color,
    val blueFill: Color,
    val red: Color,
    val redFill: Color,
    val amber: Color,
    val glassTint: Color
)

private val LightColors = FnColors(
    dark = false,
    background = Color(0xFFF2F2F7),
    surface = Color.White,
    fill = Color(0x1F767680),
    separator = Color(0x333C3C43),
    label = Color.Black,
    secondaryLabel = Color(0xFF6A6A70),
    green = Color(0xFF1C7C36),
    greenFill = Color(0xFF1F8A3D),
    blue = Color(0xFF0067D6),
    blueFill = Color(0xFF0A6FE0),
    red = Color(0xFFD02A20),
    redFill = Color(0xFFE0352B),
    amber = Color(0xFF9A5B00),
    glassTint = Color(0x99FFFFFF)
)

private val DarkColors = FnColors(
    dark = true,
    background = Color.Black,
    surface = Color(0xFF1C1C1E),
    fill = Color(0x3D767680),
    separator = Color(0x66545458),
    label = Color.White,
    secondaryLabel = Color(0xFF9E9EA6),
    green = Color(0xFF30D158),
    greenFill = Color(0xFF248A3D),
    blue = Color(0xFF409CFF),
    blueFill = Color(0xFF0A6FE0),
    red = Color(0xFFFF6961),
    redFill = Color(0xFFE0352B),
    amber = Color(0xFFFFB340),
    glassTint = Color(0x8C1E1E22)
)

val LocalFnColors = staticCompositionLocalOf { DarkColors }

val FnIsDark: Boolean @Composable @ReadOnlyComposable get() = LocalFnColors.current.dark
val FnBackground: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.background
val FnSurface: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.surface
val FnFill: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.fill
val FnSeparator: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.separator
val FnTextPrimary: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.label
val FnTextSecondary: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.secondaryLabel
val FnGreen: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.green
val FnGreenFill: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.greenFill
val FnBlue: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.blue
val FnBlueFill: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.blueFill
val FnRed: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.red
val FnRedFill: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.redFill
val FnAmber: Color @Composable @ReadOnlyComposable get() = LocalFnColors.current.amber

private fun text(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, tracking: Double = 0.0) =
    TextStyle(fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = tracking.em)

// The iOS text scale, on the Material slots that dialogs and buttons already read.
private val FnTypography = Typography(
    headlineLarge = text(34, 41, FontWeight.Bold, -0.012),
    headlineMedium = text(28, 34, FontWeight.Bold, -0.012),
    headlineSmall = text(22, 28, FontWeight.Bold, -0.01),
    titleLarge = text(20, 25, FontWeight.SemiBold, -0.01),
    titleMedium = text(17, 22, FontWeight.SemiBold, -0.008),
    titleSmall = text(15, 20, FontWeight.SemiBold),
    bodyLarge = text(17, 22, tracking = -0.008),
    bodyMedium = text(15, 20),
    bodySmall = text(13, 18),
    labelLarge = text(17, 22, FontWeight.SemiBold, -0.008),
    labelMedium = text(13, 18, FontWeight.Medium),
    labelSmall = text(12, 16, FontWeight.Medium)
)

private val FnShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(26.dp),
    large = RoundedCornerShape(26.dp),
    extraLarge = RoundedCornerShape(34.dp)
)

@Composable
fun FaceNativeTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    val c = if (dark) DarkColors else LightColors
    val base = if (dark) darkColorScheme() else lightColorScheme()
    val raised = if (dark) Color(0xFF2C2C2E) else Color.White
    CompositionLocalProvider(LocalFnColors provides c) {
        MaterialTheme(
            colorScheme = base.copy(
                primary = c.blue,
                onPrimary = if (dark) Color.Black else Color.White,
                secondary = c.blue,
                error = c.red,
                background = c.background,
                onBackground = c.label,
                surface = c.surface,
                onSurface = c.label,
                surfaceVariant = c.fill,
                onSurfaceVariant = c.secondaryLabel,
                outline = c.separator,
                outlineVariant = c.separator,
                surfaceContainerLowest = c.background,
                surfaceContainerLow = c.background,
                surfaceContainer = raised,
                surfaceContainerHigh = raised,
                surfaceContainerHighest = raised
            ),
            typography = FnTypography,
            shapes = FnShapes,
            content = content
        )
    }
}
