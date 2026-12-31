package com.rikkaminis.app.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp

// Use the same brand accent for Material controls, composer actions and links.
// Page < card < modal < detail are deliberately distinct in the dark scheme.
// Chat itself keeps the black/white canvas used by the activity startup theme.
internal val LightColorScheme = lightColorScheme(
    primary = LightChatPalette.sendButton,
    onPrimary = Color.White,
    primaryContainer = Color(0xFFBCECF3),
    onPrimaryContainer = Color(0xFF003841),
    secondary = Color(0xFF415F6A),
    onSecondary = Color.White,
    secondaryContainer = LightChatPalette.userBubble,
    onSecondaryContainer = Color(0xFF123942),
    tertiary = Color(0xFF805408),
    onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDEA6),
    onTertiaryContainer = Color(0xFF472A00),
    background = Color(0xFFF1F5F8),
    onBackground = LightChatPalette.primaryText,
    surface = Color(0xFFF1F5F8),
    onSurface = LightChatPalette.primaryText,
    surfaceVariant = Color.White,
    onSurfaceVariant = LightChatPalette.secondaryText,
    surfaceContainerLowest = Color(0xFFF1F5F8),
    surfaceContainerLow = Color.White,
    surfaceContainer = Color.White,
    surfaceContainerHigh = Color(0xFFEAF1F5),
    surfaceContainerHighest = Color(0xFFDFE9EE),
    outline = Color(0xFF697B83),
    outlineVariant = Color(0xFFCBD7DE),
    inverseSurface = Color(0xFF273339),
    inverseOnSurface = Color(0xFFEBF2F5),
    inversePrimary = DarkChatPalette.sendButton,
)

internal val DarkColorScheme = darkColorScheme(
    primary = DarkChatPalette.sendButton,
    onPrimary = Color(0xFF003640),
    primaryContainer = Color(0xFF124F5A),
    onPrimaryContainer = Color(0xFFBCECF3),
    secondary = Color(0xFFB3D1DC),
    onSecondary = Color(0xFF183440),
    secondaryContainer = DarkChatPalette.userBubble,
    onSecondaryContainer = Color(0xFFD2F2FA),
    tertiary = Color(0xFFF7C16A),
    onTertiary = Color(0xFF452B00),
    tertiaryContainer = Color(0xFF60400B),
    onTertiaryContainer = Color(0xFFFFDEA6),
    background = Color(0xFF0E1419),
    onBackground = DarkChatPalette.primaryText,
    surface = Color(0xFF0E1419),
    onSurface = DarkChatPalette.primaryText,
    surfaceVariant = Color(0xFF1B232A),
    onSurfaceVariant = DarkChatPalette.secondaryText,
    surfaceContainerLowest = DarkChatPalette.background,
    surfaceContainerLow = Color(0xFF1B232A),
    surfaceContainer = Color(0xFF232D35),
    surfaceContainerHigh = Color(0xFF303C46),
    surfaceContainerHighest = Color(0xFF3B4954),
    outline = Color(0xFF92A4AF),
    outlineVariant = Color(0xFF485963),
    inverseSurface = Color(0xFFE0E9EE),
    inverseOnSurface = Color(0xFF202B31),
    inversePrimary = LightChatPalette.sendButton,
)

// App-wide FAB accent color.
// Reads from ChatPalette so it follows the in-app theme override (theme_mode pref),
// not android.isSystemInDarkTheme(), which only tracks the system setting.
@Composable
fun minisFabColor(): Color = LocalChatPalette.current.fabAccent

// App-wide shape system — larger corners for a modern, friendly feel
// DropdownMenu uses extraSmall, Dialog uses extraLarge, BottomSheet uses extraLarge
private val MinisShapes = Shapes(
    extraSmall = RoundedCornerShape(12.dp),   // DropdownMenu, Tooltip, OutlinedTextField default
    small = RoundedCornerShape(12.dp),        // Chip, TextField
    medium = RoundedCornerShape(20.dp),       // Card, Snackbar
    large = RoundedCornerShape(24.dp),        // NavigationDrawer
    extraLarge = RoundedCornerShape(28.dp),   // Dialog, BottomSheet
)

@Composable
fun MinisTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    fontScale: Float = 1f,
    content: @Composable () -> Unit,
) {
    val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme
    val typography = scaledTypography(fontScale)
    val chatPalette = if (darkTheme) DarkChatPalette else LightChatPalette

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = MinisShapes,
        typography = typography,
    ) {
        CompositionLocalProvider(LocalChatPalette provides chatPalette, content = content)
    }
}

private fun TextStyle.scale(factor: Float): TextStyle =
    if (factor == 1f) this else copy(fontSize = fontSize * factor, lineHeight = lineHeight * factor)

private fun scaledTypography(factor: Float): Typography {
    val base = Typography()
    return Typography(
        displayLarge = base.displayLarge.scale(factor),
        displayMedium = base.displayMedium.scale(factor),
        displaySmall = base.displaySmall.scale(factor),
        headlineLarge = base.headlineLarge.scale(factor),
        headlineMedium = base.headlineMedium.scale(factor),
        headlineSmall = base.headlineSmall.scale(factor),
        titleLarge = base.titleLarge.scale(factor),
        titleMedium = base.titleMedium.scale(factor),
        titleSmall = base.titleSmall.scale(factor),
        bodyLarge = base.bodyLarge.scale(factor),
        bodyMedium = base.bodyMedium.scale(factor),
        bodySmall = base.bodySmall.scale(factor),
        labelLarge = base.labelLarge.scale(factor),
        labelMedium = base.labelMedium.scale(factor),
        labelSmall = base.labelSmall.scale(factor),
    )
}
