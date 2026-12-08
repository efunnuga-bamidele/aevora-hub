package org.aevora.agent.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf

private val LocalExtraColors = staticCompositionLocalOf { LightExtra }

/**
 * The one app theme: Material 3 light and dark schemes built from the brand colour, with dynamic
 * colour off so every device shows the same Aevora colours.
 */
@Composable
fun AevoraTheme(dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalExtraColors provides if (dark) DarkExtra else LightExtra) {
        MaterialTheme(
            colorScheme = if (dark) DarkColors else LightColors,
            typography = AevoraTypography,
            shapes = AevoraShapes,
            content = content,
        )
    }
}

object AevoraTheme {
    /** The brand bar and status colours of the current theme. */
    val extra: AevoraExtraColors
        @Composable
        @ReadOnlyComposable
        get() = LocalExtraColors.current
}
