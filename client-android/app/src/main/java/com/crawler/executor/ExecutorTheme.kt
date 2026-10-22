package com.crawler.executor

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal object ConsoleColors {
    val Background = Color(0xFFF6F8FB)
    val Ink = Color(0xFF1D2939)
    val Muted = Color(0xFF667085)
    val Primary = Color(0xFF3B5CCC)
    val PrimarySoft = Color(0xFFEEF2FF)
    val Line = Color(0xFFE4E7EC)
    val Success = Color(0xFF127A5B)
    val SuccessSoft = Color(0xFFEAF7F1)
    val Warning = Color(0xFF9A6700)
    val WarningSoft = Color(0xFFFFF7E0)
    val Error = Color(0xFFB42318)
    val ErrorSoft = Color(0xFFFEECEB)
}

private val ConsoleTypography = Typography(
    headlineMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 26.sp, lineHeight = 34.sp),
    titleLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold, fontSize = 21.sp, lineHeight = 29.sp),
    titleMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, lineHeight = 24.sp),
    titleSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 21.sp),
    bodyLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 15.sp, lineHeight = 23.sp),
    bodyMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 14.sp, lineHeight = 22.sp),
    bodySmall = TextStyle(fontFamily = FontFamily.SansSerif, fontSize = 12.sp, lineHeight = 19.sp),
    labelLarge = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 20.sp),
    labelMedium = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 12.sp, lineHeight = 18.sp),
    labelSmall = TextStyle(fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Medium, fontSize = 11.sp, lineHeight = 16.sp),
)

@Composable
internal fun ExecutorTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = ConsoleColors.Primary, onPrimary = Color.White,
            primaryContainer = ConsoleColors.PrimarySoft, onPrimaryContainer = ConsoleColors.Primary,
            secondary = ConsoleColors.Primary, onSecondary = Color.White,
            secondaryContainer = ConsoleColors.PrimarySoft, onSecondaryContainer = ConsoleColors.Primary,
            background = ConsoleColors.Background,
            onBackground = ConsoleColors.Ink, surface = Color.White, onSurface = ConsoleColors.Ink,
            surfaceVariant = ConsoleColors.Background, onSurfaceVariant = ConsoleColors.Muted,
            outline = Color(0xFF98A2B3), outlineVariant = ConsoleColors.Line,
            error = ConsoleColors.Error, onError = Color.White,
            errorContainer = ConsoleColors.ErrorSoft, onErrorContainer = ConsoleColors.Error,
        ),
        typography = ConsoleTypography,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(6.dp), small = RoundedCornerShape(10.dp),
            medium = RoundedCornerShape(12.dp), large = RoundedCornerShape(16.dp), extraLarge = RoundedCornerShape(20.dp),
        ),
        content = content,
    )
}
