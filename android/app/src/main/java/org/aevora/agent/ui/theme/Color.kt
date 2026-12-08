package org.aevora.agent.ui.theme

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/** The brand colour, the same as the launcher icon's background (res/values/ic_launcher_colors.xml). */
val AevoraBrand = Color(0xFF3F2D8C)

internal val LightColors = lightColorScheme(
    primary = AevoraBrand,
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFE6DEFF),
    onPrimaryContainer = Color(0xFF1C0062),
    inversePrimary = Color(0xFFC9BEFF),
    secondary = Color(0xFF5E5A71),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE4DFF9),
    onSecondaryContainer = Color(0xFF1B182B),
    tertiary = Color(0xFF7A5266),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E8),
    onTertiaryContainer = Color(0xFF2F1122),
    background = Color(0xFFFCF8FF),
    onBackground = Color(0xFF1C1B20),
    surface = Color(0xFFFCF8FF),
    onSurface = Color(0xFF1C1B20),
    surfaceVariant = Color(0xFFE5E0EC),
    onSurfaceVariant = Color(0xFF48454F),
    outline = Color(0xFF79757F),
    outlineVariant = Color(0xFFC9C4D0),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF6F2FA),
    surfaceContainer = Color(0xFFF0ECF4),
    surfaceContainerHigh = Color(0xFFEBE6EF),
    surfaceContainerHighest = Color(0xFFE5E1E9),
)

internal val DarkColors = darkColorScheme(
    primary = Color(0xFFC9BEFF),
    onPrimary = Color(0xFF2E1A80),
    primaryContainer = Color(0xFF45339A),
    onPrimaryContainer = Color(0xFFE6DEFF),
    inversePrimary = AevoraBrand,
    secondary = Color(0xFFC8C2DC),
    onSecondary = Color(0xFF302D41),
    secondaryContainer = Color(0xFF474459),
    onSecondaryContainer = Color(0xFFE4DFF9),
    tertiary = Color(0xFFEBB8CF),
    onTertiary = Color(0xFF472637),
    tertiaryContainer = Color(0xFF603B4E),
    onTertiaryContainer = Color(0xFFFFD8E8),
    background = Color(0xFF141318),
    onBackground = Color(0xFFE5E1E9),
    surface = Color(0xFF141318),
    onSurface = Color(0xFFE5E1E9),
    surfaceVariant = Color(0xFF48454F),
    onSurfaceVariant = Color(0xFFC9C4D0),
    outline = Color(0xFF938F99),
    outlineVariant = Color(0xFF48454F),
    surfaceContainerLowest = Color(0xFF0F0D13),
    surfaceContainerLow = Color(0xFF1C1B20),
    surfaceContainer = Color(0xFF201F25),
    surfaceContainerHigh = Color(0xFF2B292F),
    surfaceContainerHighest = Color(0xFF36343A),
)

/**
 * Colours Material 3 has no role for: the brand bar at the top of each screen (dark in both modes,
 * so the system's light status-bar icons stay readable), and the green / amber status tone.
 * Red uses the colour scheme's error roles.
 */
@Immutable
data class AevoraExtraColors(
    val bar: Color,
    val onBar: Color,
    val onBarMuted: Color,
    val ok: Color,
    val onOk: Color,
    val warn: Color,
    val onWarn: Color,
    val warnContainer: Color,
    val onWarnContainer: Color,
)

internal val LightExtra = AevoraExtraColors(
    bar = AevoraBrand,
    onBar = Color(0xFFFFFFFF),
    onBarMuted = Color(0xFFD9D1FF),
    ok = Color(0xFF2E7D32),
    onOk = Color(0xFFFFFFFF),
    warn = Color(0xFFF9A825),
    onWarn = Color(0xFF3A2A00),
    warnContainer = Color(0xFFFFE7A8),
    onWarnContainer = Color(0xFF3A2A00),
)

internal val DarkExtra = AevoraExtraColors(
    bar = Color(0xFF241D3D),
    onBar = Color(0xFFE6DEFF),
    onBarMuted = Color(0xFFB9AFE0),
    ok = Color(0xFF81C784),
    onOk = Color(0xFF0A3910),
    warn = Color(0xFFFFD54F),
    onWarn = Color(0xFF3A2A00),
    warnContainer = Color(0xFF574300),
    onWarnContainer = Color(0xFFFFE08A),
)
