package ru.rin.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily

private fun withFamily(t: Typography, f: FontFamily): Typography {
    fun TextStyle.u() = copy(fontFamily = f)
    return Typography(
        displayLarge = t.displayLarge.u(), displayMedium = t.displayMedium.u(), displaySmall = t.displaySmall.u(),
        headlineLarge = t.headlineLarge.u(), headlineMedium = t.headlineMedium.u(), headlineSmall = t.headlineSmall.u(),
        titleLarge = t.titleLarge.u(), titleMedium = t.titleMedium.u(), titleSmall = t.titleSmall.u(),
        bodyLarge = t.bodyLarge.u(), bodyMedium = t.bodyMedium.u(), bodySmall = t.bodySmall.u(),
        labelLarge = t.labelLarge.u(), labelMedium = t.labelMedium.u(), labelSmall = t.labelSmall.u()
    )
}

@Composable
fun RinApp(theme: RinTheme, family: FontFamily, content: @Composable () -> Unit) {
    val text = theme.cText
    val scheme = darkColorScheme(
        primary = theme.cAccent,
        onPrimary = androidx.compose.ui.graphics.Color(0xFF111111),
        secondary = theme.cAccent,
        background = theme.cBg1,
        onBackground = text,
        surface = theme.cSurface,
        onSurface = text,
        surfaceVariant = theme.cSurface,
        onSurfaceVariant = text.copy(alpha = 0.65f),
        secondaryContainer = theme.cAccent.copy(alpha = 0.22f),
        onSecondaryContainer = text,
        outline = text.copy(alpha = 0.25f),
        outlineVariant = text.copy(alpha = 0.12f)
    )
    MaterialTheme(colorScheme = scheme, typography = withFamily(Typography(), family)) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(theme.cBg1, theme.cBg2)))
                .texture(theme.texture, text.copy(alpha = 0.035f))
        ) {
            content()
        }
    }
}
