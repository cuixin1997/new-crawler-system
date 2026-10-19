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
    val Background = Color(0xFFF3F6FB)
    val Ink = Color(0xFF182B49)
    val Muted = Color(0xFF748198)
    val Primary = Color(0xFF244B85)
    val Line = Color(0xFFE7ECF4)
    val Success = Color(0xFF16836D)
    val SuccessSoft = Color(0xFFE8F5EF)
    val Warning = Color(0xFFAA7015)
    val Error = Color(0xFFC1545F)
    val ErrorSoft = Color(0xFFFFEFF0)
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
            primaryContainer = Color(0xFFE7EFFB), onPrimaryContainer = ConsoleColors.Primary,
            secondary = ConsoleColors.Success, background = ConsoleColors.Background,
            onBackground = ConsoleColors.Ink, surface = Color.White, onSurface = ConsoleColors.Ink,
            surfaceVariant = Color(0xFFEDF1F7), onSurfaceVariant = ConsoleColors.Muted,
            outline = Color(0xFFB8C3D4), outlineVariant = ConsoleColors.Line, error = ConsoleColors.Error,
        ),
        typography = ConsoleTypography,
        shapes = Shapes(
            extraSmall = RoundedCornerShape(8.dp), small = RoundedCornerShape(12.dp),
            medium = RoundedCornerShape(16.dp), large = RoundedCornerShape(22.dp), extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
}
