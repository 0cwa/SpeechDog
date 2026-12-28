package dev.notune.transcribe.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.notune.transcribe.app
import dev.notune.transcribe.settings.Settings

/** Collie warm light palette (Burnt Terracotta + Forest Sage + Warm Paper). */
private val LightColors = lightColorScheme(
    primary = Color(0xFF96390C), onPrimary = Color.White,
    primaryContainer = Color(0xFFFFDCC7), onPrimaryContainer = Color(0xFF361100),
    secondary = Color(0xFF4A6542), onSecondary = Color.White,
    secondaryContainer = Color(0xFFDCE8C8), onSecondaryContainer = Color(0xFF203A29),
    tertiary = Color(0xFF7A5524), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFFFDEA8), onTertiaryContainer = Color(0xFF291800),
    error = Color(0xFFBA1A1A), onError = Color.White,
    errorContainer = Color(0xFFFFDAD6), onErrorContainer = Color(0xFF410002),
    background = Color(0xFFFFF8F0), onBackground = Color(0xFF24130D),
    surface = Color(0xFFFFF8F0), onSurface = Color(0xFF24130D),
    surfaceVariant = Color(0xFFF4E9DC), onSurfaceVariant = Color(0xFF5A4033),
    outline = Color(0xFF8C7263), outlineVariant = Color(0xFFDECFC0),
    inverseSurface = Color(0xFF382822), inverseOnSurface = Color(0xFFFDF0E5), inversePrimary = Color(0xFFF2982B),
    surfaceContainerLowest = Color.White, surfaceContainerLow = Color(0xFFFAF1E6),
    surfaceContainer = Color(0xFFF4E9DC), surfaceContainerHigh = Color(0xFFECE0D1),
    surfaceContainerHighest = Color(0xFFE4D6C5),
    surfaceDim = Color(0xFFDCCEC0), surfaceBright = Color(0xFFFFF8F0),
)

/** Collie warm dark palette (Warm Amber + Muted Sage + Espresso Ink). */
private val DarkColors = darkColorScheme(
    primary = Color(0xFFF2982B), onPrimary = Color(0xFF24130D),
    primaryContainer = Color(0xFF6B2705), onPrimaryContainer = Color(0xFFFFDCC7),
    secondary = Color(0xFFB7C597), onSecondary = Color(0xFF203A29),
    secondaryContainer = Color(0xFF2F4F3A), onSecondaryContainer = Color(0xFFE2EBCF),
    tertiary = Color(0xFFE5C185), onTertiary = Color(0xFF422C05),
    tertiaryContainer = Color(0xFF5C4214), onTertiaryContainer = Color(0xFFFFDEA8),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF160D09), onBackground = Color(0xFFFFF3DF),
    surface = Color(0xFF160D09), onSurface = Color(0xFFFFF3DF),
    surfaceVariant = Color(0xFF2F201A), onSurfaceVariant = Color(0xFFD8C3B2),
    outline = Color(0xFF9F8A7B), outlineVariant = Color(0xFF4E3B31),
    inverseSurface = Color(0xFFFFF3DF), inverseOnSurface = Color(0xFF24130D), inversePrimary = Color(0xFF96390C),
    surfaceContainerLowest = Color(0xFF0F0906), surfaceContainerLow = Color(0xFF1E130E),
    surfaceContainer = Color(0xFF241712), surfaceContainerHigh = Color(0xFF2E1E18),
    surfaceContainerHighest = Color(0xFF39261F),
    surfaceDim = Color(0xFF160D09), surfaceBright = Color(0xFF3E2B23),
)

private val AppShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

private val AppTypography = Typography().run {
    // Long words, as German has many, break where a person would break them.
    fun TextStyle.hyphenated() = copy(hyphens = Hyphens.Auto)
    fun TextStyle.strong() = hyphenated().copy(fontWeight = FontWeight.SemiBold)
    copy(
        headlineMedium = headlineMedium.strong(),
        headlineSmall = headlineSmall.strong(),
        titleLarge = titleLarge.strong(),
        titleMedium = titleMedium.strong(),
        titleSmall = titleSmall.hyphenated(),
        bodyLarge = bodyLarge.hyphenated(),
        bodyMedium = bodyMedium.hyphenated(),
        bodySmall = bodySmall.hyphenated(),
        labelLarge = labelLarge.hyphenated(),
    )
}

@Composable
fun isAppDark(): Boolean {
    val theme by LocalContext.current.app.settings.theme.flow.collectAsStateWithLifecycle()
    return when (theme) {
        Settings.Theme.SYSTEM -> isSystemInDarkTheme()
        Settings.Theme.LIGHT -> false
        Settings.Theme.DARK -> true
    }
}

@Composable
fun isAppPureBlack(): Boolean {
    val pureBlack by LocalContext.current.app.settings.pureBlack.flow.collectAsStateWithLifecycle()
    return pureBlack
}

internal fun ColorScheme.withPureBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
)

internal fun ColorScheme.topAppBarScrolledContainerColor(): Color =
    if (background == Color.Black) surface else surfaceContainer

/** The look of every screen, the panel, the keyboard and the subtitles. */
@Composable
fun AppTheme(
    dark: Boolean = isAppDark(),
    pureBlack: Boolean = isAppPureBlack(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit,
) {
    val context = LocalContext.current
    val baseColors: ColorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> DarkColors
        else -> LightColors
    }
    val colors = if (dark && pureBlack) baseColors.withPureBlack() else baseColors
    MaterialTheme(colorScheme = colors, shapes = AppShapes, typography = AppTypography, content = content)
}
