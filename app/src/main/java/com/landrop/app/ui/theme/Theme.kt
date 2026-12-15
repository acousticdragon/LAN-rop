package com.landrop.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

val BgDark = Color(0xFF0E1015)
val SurfaceDark = Color(0xFF171A22)
val TextPrimary = Color(0xFFF3F5F8)
val TextMuted = Color(0xFF8B93A7)
val AccentBlue = Color(0xFF38BDF8)
val SuccessGreen = Color(0xFF2ED573)
val WarningAmber = Color(0xFFFFA502)

private val DarkScheme = darkColorScheme(
    background = BgDark,
    surface = SurfaceDark,
    onBackground = TextPrimary,
    onSurface = TextPrimary
)

@Composable
fun LanDropTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkScheme,
        content = content
    )
}
