package com.example.vs_sc.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val AnalyzerColors = lightColorScheme(
    primary = Color(0xFF006BC7),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFDDEEFF),
    onPrimaryContainer = Color(0xFF064A87),
    secondaryContainer = Color(0xFFDBEDFF),
    onSecondaryContainer = Color(0xFF064A87),
    background = Color(0xFFF9FBFD),
    surface = Color.White,
    surfaceVariant = Color(0xFFE9EFF5),
    onSurface = Color(0xFF0C192C),
    onSurfaceVariant = Color(0xFF47566A),
    outline = Color(0xFF8493A5),
    outlineVariant = Color(0xFFDFE7EF),
    surfaceContainerLow = Color(0xFFF2F5F8),
)

@Composable
fun Vs_scTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = AnalyzerColors, typography = Typography, content = content)
}
