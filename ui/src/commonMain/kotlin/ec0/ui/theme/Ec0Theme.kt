/*
 * Part of ec0 — SPDX-License-Identifier: GPL-3.0-only
 *
 * ec0 design system — Material 3 Expressive language:
 *   - Curated wide tonal palettes (Amber, Violet, Teal, Cobalt) in Dark & Light
 *   - Expressive Typography scale with strong weight contrast & tabular numerals
 *   - Oversized expressive corner geometry (`Ec0Shapes`)
 *   - Spring-driven motion tokens (`Ec0Motion` + `MotionScheme.expressive()`)
 *   - Theme-aware `LocalEc0Colors` provided via `CompositionLocalProvider`
 */
package ec0.ui.theme

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// ---- Motion: calm, crisp springs + reduced-motion CompositionLocal ----
val LocalReducedMotion = staticCompositionLocalOf { false }

object Ec0Motion {
    fun <T> bouncy() = spring<T>(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium)
    fun <T> snappy() = spring<T>(dampingRatio = 0.86f, stiffness = Spring.StiffnessMedium)
    fun <T> gentle() = spring<T>(dampingRatio = 0.94f, stiffness = Spring.StiffnessLow)
}

// ---- Shapes: crisp architectural drafting geometry with true capsule pills ----
object Ec0Shapes {
    val hero = RoundedCornerShape(10.dp)
    val card = RoundedCornerShape(8.dp)
    val tile = RoundedCornerShape(6.dp)
    val chip = RoundedCornerShape(4.dp)
    val pill = RoundedCornerShape(50)
}

// ---- Expressive Typography: crisp display scale, generous weight contrast, tabular figures ----
val Ec0Typography: Typography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.ExtraBold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.5).sp,
        fontFeatureSettings = "tnum",
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 26.sp,
        lineHeight = 32.sp,
        letterSpacing = (-0.3).sp,
        fontFeatureSettings = "tnum",
    ),
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp,
        fontFeatureSettings = "tnum",
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.15).sp,
        fontFeatureSettings = "tnum",
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = 0.sp,
        fontFeatureSettings = "tnum",
    ),
    titleSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        letterSpacing = 0.05.sp,
        fontFeatureSettings = "tnum",
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 23.sp,
        fontFeatureSettings = "tnum",
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontFeatureSettings = "tnum",
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 17.sp,
        fontFeatureSettings = "tnum",
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontFeatureSettings = "tnum",
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontFeatureSettings = "tnum",
    ),
    labelSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        fontFeatureSettings = "tnum",
    ),
)

/** Curated architectural & studio seeds. [id] is what [ec0.ui.models.SettingsState.themeSeed] stores. */
enum class Ec0Seed(val id: String, val label: String, val swatch: Color) {
    ARCHITECTURAL("blueprint", "Blueprint & Daylight", Color(0xFF0B213B)),
    STUDIO("studio", "Monochrome Studio", Color(0xFFE5E7EB)),
    AMBER("amber", "Warm Amber", Color(0xFFFFB947)),
    VIOLET("violet", "Electric Violet", Color(0xFFD0BCFF)),
    TEAL("teal", "Jade Teal", Color(0xFF7CD5CB)),
    COBALT("cobalt", "Cobalt Spark", Color(0xFF8AB4F8));

    companion object {
        fun fromId(id: String?): Ec0Seed = when (id?.lowercase()) {
            null, "", "studio" -> STUDIO
            "blueprint", "daylight", "architectural" -> ARCHITECTURAL
            else -> entries.firstOrNull { it.id == id.lowercase() } ?: STUDIO
        }
    }
}

// ---- Extended semantic colors — adapted for both Dark & Light modes and seed ----
data class Ec0Colors(
    val localSend: Color,
    val synergy: Color,
    val kdeConnect: Color,
    val success: Color,
    val warning: Color,
    val heroContainer: Color,
    val onHeroContainer: Color,
)

private fun semanticColorsFor(dark: Boolean, scheme: ColorScheme): Ec0Colors = if (dark) {
    Ec0Colors(
        localSend = Color(0xFF38BDF8),
        synergy = Color(0xFFC4B5FD),
        kdeConnect = Color(0xFF6EE7B7),
        success = Color(0xFF34D399),
        warning = Color(0xFFFBBF24),
        heroContainer = scheme.primaryContainer,
        onHeroContainer = scheme.onPrimaryContainer,
    )
} else {
    Ec0Colors(
        localSend = Color(0xFF0284C7),
        synergy = Color(0xFF6D28D9),
        kdeConnect = Color(0xFF059669),
        success = Color(0xFF059669),
        warning = Color(0xFFD97706),
        heroContainer = scheme.primaryContainer,
        onHeroContainer = scheme.onPrimaryContainer,
    )
}

val LocalEc0Colors = staticCompositionLocalOf {
    Ec0Colors(
        localSend = Color(0xFF38BDF8),
        synergy = Color(0xFFC4B5FD),
        kdeConnect = Color(0xFF6EE7B7),
        success = Color(0xFF34D399),
        warning = Color(0xFFFBBF24),
        heroContainer = Color(0xFF18181D),
        onHeroContainer = Color(0xFFFAFAFA),
    )
}

private fun darkScheme(
    primary: Color, onPrimary: Color, primaryContainer: Color, onPrimaryContainer: Color,
    secondary: Color, onSecondary: Color, secondaryContainer: Color, onSecondaryContainer: Color,
    tertiary: Color, onTertiary: Color, tertiaryContainer: Color, onTertiaryContainer: Color,
    surface: Color, onSurface: Color, onSurfaceVariant: Color,
    outline: Color, outlineVariant: Color,
    containerLowest: Color, containerLow: Color, container: Color, containerHigh: Color, containerHighest: Color,
): ColorScheme = darkColorScheme(
    primary = primary, onPrimary = onPrimary,
    primaryContainer = primaryContainer, onPrimaryContainer = onPrimaryContainer,
    secondary = secondary, onSecondary = onSecondary,
    secondaryContainer = secondaryContainer, onSecondaryContainer = onSecondaryContainer,
    tertiary = tertiary, onTertiary = onTertiary,
    tertiaryContainer = tertiaryContainer, onTertiaryContainer = onTertiaryContainer,
    error = Color(0xFFF87171), onError = Color(0xFF450A0A),
    errorContainer = Color(0xFF7F1D1D), onErrorContainer = Color(0xFFFEE2E2),
    surface = surface, onSurface = onSurface,
    surfaceVariant = containerHighest, onSurfaceVariant = onSurfaceVariant,
    surfaceContainerLowest = containerLowest, surfaceContainerLow = containerLow,
    surfaceContainer = container, surfaceContainerHigh = containerHigh,
    surfaceContainerHighest = containerHighest,
    outline = outline, outlineVariant = outlineVariant,
)

private fun lightScheme(
    primary: Color, onPrimary: Color, primaryContainer: Color, onPrimaryContainer: Color,
    secondary: Color, onSecondary: Color, secondaryContainer: Color, onSecondaryContainer: Color,
    tertiary: Color, onTertiary: Color, tertiaryContainer: Color, onTertiaryContainer: Color,
    surface: Color, onSurface: Color, onSurfaceVariant: Color,
    outline: Color, outlineVariant: Color,
    containerLowest: Color, containerLow: Color, container: Color, containerHigh: Color, containerHighest: Color,
): ColorScheme = lightColorScheme(
    primary = primary, onPrimary = onPrimary,
    primaryContainer = primaryContainer, onPrimaryContainer = onPrimaryContainer,
    secondary = secondary, onSecondary = onSecondary,
    secondaryContainer = secondaryContainer, onSecondaryContainer = onSecondaryContainer,
    tertiary = tertiary, onTertiary = onTertiary,
    tertiaryContainer = tertiaryContainer, onTertiaryContainer = onTertiaryContainer,
    error = Color(0xFFDC2626), onError = Color(0xFFFFFFFF),
    errorContainer = Color(0xFFFEE2E2), onErrorContainer = Color(0xFF7F1D1D),
    surface = surface, onSurface = onSurface,
    surfaceVariant = containerHigh, onSurfaceVariant = onSurfaceVariant,
    surfaceContainerLowest = containerLowest, surfaceContainerLow = containerLow,
    surfaceContainer = container, surfaceContainerHigh = containerHigh,
    surfaceContainerHighest = containerHighest,
    outline = outline, outlineVariant = outlineVariant,
)

// ---- Architectural Default: Blueprint (Prussian Cyanotype) & Daylight (Warm Vellum + Forest Ink) ----
private val BlueprintDark = darkScheme(
    primary = Color(0xFFE7F2FF), onPrimary = Color(0xFF0A1E36),
    primaryContainer = Color(0xFF173A63), onPrimaryContainer = Color(0xFFEDF5FF),
    secondary = Color(0xFFB7D0EA), onSecondary = Color(0xFF0B213B),
    secondaryContainer = Color(0xFF133154), onSecondaryContainer = Color(0xFFEDF5FF),
    tertiary = Color(0xFFE66B4C), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFF3E2226), onTertiaryContainer = Color(0xFFFFDAD1),
    surface = Color(0xFF0B213B), onSurface = Color(0xFFEDF5FF), onSurfaceVariant = Color(0xFF9BBBE0),
    outline = Color(0xFF4A739E), outlineVariant = Color(0xFF1D4168),
    containerLowest = Color(0xFF07182C), containerLow = Color(0xFF0D2542),
    container = Color(0xFF0F2948), containerHigh = Color(0xFF133154), containerHighest = Color(0xFF193C66),
)

private val DaylightLight = lightScheme(
    primary = Color(0xFF1B3A2B), onPrimary = Color(0xFFF8F5EC),
    primaryContainer = Color(0xFFE5DFCE), onPrimaryContainer = Color(0xFF172E22),
    secondary = Color(0xFF324F40), onSecondary = Color(0xFFFAF6EC),
    secondaryContainer = Color(0xFFEEE7D7), onSecondaryContainer = Color(0xFF172E22),
    tertiary = Color(0xFFB84A2D), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFF5DDD4), onTertiaryContainer = Color(0xFF5A1D0D),
    surface = Color(0xFFF3EEE2), onSurface = Color(0xFF172E22), onSurfaceVariant = Color(0xFF4A6457),
    outline = Color(0xFF5E7568), outlineVariant = Color(0xFFD5CEBD),
    containerLowest = Color(0xFFFAF6EC), containerLow = Color(0xFFF7F2E7),
    container = Color(0xFFEEE7D7), containerHigh = Color(0xFFE6DEC9), containerHighest = Color(0xFFDDD4BC),
)

// ---- Monochrome Studio: Linear × Raycast obsidian & crisp pure white ----
private val StudioDark = darkScheme(
    primary = Color(0xFFFAFAFA), onPrimary = Color(0xFF09090B),
    primaryContainer = Color(0xFF1F1F26), onPrimaryContainer = Color(0xFFFAFAFA),
    secondary = Color(0xFFA1A1AA), onSecondary = Color(0xFF09090B),
    secondaryContainer = Color(0xFF18181D), onSecondaryContainer = Color(0xFFE4E4E7),
    tertiary = Color(0xFF60A5FA), onTertiary = Color(0xFF0B192C),
    tertiaryContainer = Color(0xFF172554), onTertiaryContainer = Color(0xFFDBEAFE),
    surface = Color(0xFF09090B), onSurface = Color(0xFFFAFAFA), onSurfaceVariant = Color(0xFFA1A1AA),
    outline = Color(0xFF3F3F46), outlineVariant = Color(0xFF232329),
    containerLowest = Color(0xFF050507), containerLow = Color(0xFF0E0E11),
    container = Color(0xFF131317), containerHigh = Color(0xFF1B1B21), containerHighest = Color(0xFF24242C),
)

private val StudioLight = lightScheme(
    primary = Color(0xFF18181B), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF4F4F5), onPrimaryContainer = Color(0xFF18181B),
    secondary = Color(0xFF52525B), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF4F4F5), onSecondaryContainer = Color(0xFF27272A),
    tertiary = Color(0xFF2563EB), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFDBEAFE), onTertiaryContainer = Color(0xFF1E3A8A),
    surface = Color(0xFFFFFFFF), onSurface = Color(0xFF09090B), onSurfaceVariant = Color(0xFF52525B),
    outline = Color(0xFF71717A), outlineVariant = Color(0xFFE4E4E7),
    containerLowest = Color(0xFFFFFFFF), containerLow = Color(0xFFFAFAFB),
    container = Color(0xFFF4F4F6), containerHigh = Color(0xFFECEEF1), containerHighest = Color(0xFFE4E4E7),
)

// ---- Warm Amber: cold void, warm signal ----
private val AmberDark = darkScheme(
    primary = Color(0xFFFFB947), onPrimary = Color(0xFF422C00),
    primaryContainer = Color(0xFF5D4000), onPrimaryContainer = Color(0xFFFFDDB0),
    secondary = Color(0xFFD7C3A8), onSecondary = Color(0xFF3A2E1B),
    secondaryContainer = Color(0xFF524430), onSecondaryContainer = Color(0xFFF4DFC3),
    tertiary = Color(0xFF67D4FF), onTertiary = Color(0xFF003549),
    tertiaryContainer = Color(0xFF004D68), onTertiaryContainer = Color(0xFFBEE9FF),
    surface = Color(0xFF131316), onSurface = Color(0xFFE6E6EB), onSurfaceVariant = Color(0xFFB8BAC4),
    outline = Color(0xFF858894), outlineVariant = Color(0xFF3A3D47),
    containerLowest = Color(0xFF0C0D10), containerLow = Color(0xFF191A1F),
    container = Color(0xFF1F2127), containerHigh = Color(0xFF292B32), containerHighest = Color(0xFF34373F),
)

private val AmberLight = lightScheme(
    primary = Color(0xFF825500), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFDDB0), onPrimaryContainer = Color(0xFF291800),
    secondary = Color(0xFF705B3E), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFCEDD6), onSecondaryContainer = Color(0xFF271904),
    tertiary = Color(0xFF00668B), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFC3E8FF), onTertiaryContainer = Color(0xFF001E2C),
    surface = Color(0xFFFFF8F3), onSurface = Color(0xFF201A12), onSurfaceVariant = Color(0xFF4F4539),
    outline = Color(0xFF817567), outlineVariant = Color(0xFFD2C4B4),
    containerLowest = Color(0xFFFFFFFF), containerLow = Color(0xFFFBF2E7),
    container = Color(0xFFF5ECE0), containerHigh = Color(0xFFEFE6DA), containerHighest = Color(0xFFE9E0D4),
)

// ---- Electric Violet ----
private val VioletDark = darkScheme(
    primary = Color(0xFFD0BCFF), onPrimary = Color(0xFF381E72),
    primaryContainer = Color(0xFF4F378B), onPrimaryContainer = Color(0xFFEADDFF),
    secondary = Color(0xFFCCC2DC), onSecondary = Color(0xFF332D41),
    secondaryContainer = Color(0xFF4A4458), onSecondaryContainer = Color(0xFFE8DEF8),
    tertiary = Color(0xFFEFB8C8), onTertiary = Color(0xFF492532),
    tertiaryContainer = Color(0xFF633B48), onTertiaryContainer = Color(0xFFFFD8E4),
    surface = Color(0xFF141218), onSurface = Color(0xFFE6E0E9), onSurfaceVariant = Color(0xFFCAC4D0),
    outline = Color(0xFF938F99), outlineVariant = Color(0xFF49454F),
    containerLowest = Color(0xFF0F0D13), containerLow = Color(0xFF1D1B20),
    container = Color(0xFF211F26), containerHigh = Color(0xFF2B2930), containerHighest = Color(0xFF36343B),
)

private val VioletLight = lightScheme(
    primary = Color(0xFF6750A4), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFEADDFF), onPrimaryContainer = Color(0xFF21005D),
    secondary = Color(0xFF625B71), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE8DEF8), onSecondaryContainer = Color(0xFF1D192B),
    tertiary = Color(0xFF7D5260), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFFD8E4), onTertiaryContainer = Color(0xFF31111D),
    surface = Color(0xFFFEF7FF), onSurface = Color(0xFF1D1B20), onSurfaceVariant = Color(0xFF49454F),
    outline = Color(0xFF79747E), outlineVariant = Color(0xFFCAC4D0),
    containerLowest = Color(0xFFFFFFFF), containerLow = Color(0xFFF7F2FA),
    container = Color(0xFFF3EDF7), containerHigh = Color(0xFFECE6F0), containerHighest = Color(0xFFE6E0E9),
)

// ---- Jade Teal ----
private val TealDark = darkScheme(
    primary = Color(0xFF7CD5CB), onPrimary = Color(0xFF003733),
    primaryContainer = Color(0xFF00504A), onPrimaryContainer = Color(0xFF98F2E7),
    secondary = Color(0xFFB1CCC7), onSecondary = Color(0xFF1C3531),
    secondaryContainer = Color(0xFF324B47), onSecondaryContainer = Color(0xFFCCE8E3),
    tertiary = Color(0xFFB0C9E8), onTertiary = Color(0xFF19324B),
    tertiaryContainer = Color(0xFF314962), onTertiaryContainer = Color(0xFFD0E4FF),
    surface = Color(0xFF0E1514), onSurface = Color(0xFFDDE4E2), onSurfaceVariant = Color(0xFFBEC9C6),
    outline = Color(0xFF889390), outlineVariant = Color(0xFF3F4947),
    containerLowest = Color(0xFF090F0E), containerLow = Color(0xFF161D1C),
    container = Color(0xFF1A2120), containerHigh = Color(0xFF252B2A), containerHighest = Color(0xFF303635),
)

private val TealLight = lightScheme(
    primary = Color(0xFF006A62), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF98F2E7), onPrimaryContainer = Color(0xFF00201D),
    secondary = Color(0xFF4A635F), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCCE8E3), onSecondaryContainer = Color(0xFF05201C),
    tertiary = Color(0xFF48617A), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFD0E4FF), onTertiaryContainer = Color(0xFF001D34),
    surface = Color(0xFFF4FBF9), onSurface = Color(0xFF161D1C), onSurfaceVariant = Color(0xFF3F4947),
    outline = Color(0xFF6F7977), outlineVariant = Color(0xFFBEC9C6),
    containerLowest = Color(0xFFFFFFFF), containerLow = Color(0xFFEEF5F3),
    container = Color(0xFFE9EFED), containerHigh = Color(0xFFE3EAE8), containerHighest = Color(0xFFDDE4E2),
)

// ---- Cobalt Spark ----
private val CobaltDark = darkScheme(
    primary = Color(0xFF8AB4F8), onPrimary = Color(0xFF002E69),
    primaryContainer = Color(0xFF004494), onPrimaryContainer = Color(0xFFD6E3FF),
    secondary = Color(0xFFBEC6DC), onSecondary = Color(0xFF283041),
    secondaryContainer = Color(0xFF3E4759), onSecondaryContainer = Color(0xFFDAE2F9),
    tertiary = Color(0xFFDDACE3), onTertiary = Color(0xFF3F2844),
    tertiaryContainer = Color(0xFF573E5C), onTertiaryContainer = Color(0xFFFAD8FD),
    surface = Color(0xFF10131A), onSurface = Color(0xFFE2E2E9), onSurfaceVariant = Color(0xFFC4C6D0),
    outline = Color(0xFF8E9099), outlineVariant = Color(0xFF44474E),
    containerLowest = Color(0xFF0B0E14), containerLow = Color(0xFF181C24),
    container = Color(0xFF1C2028), containerHigh = Color(0xFF272A33), containerHighest = Color(0xFF32353E),
)

private val CobaltLight = lightScheme(
    primary = Color(0xFF1A5CC8), onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFD6E3FF), onPrimaryContainer = Color(0xFF001B3E),
    secondary = Color(0xFF565E71), onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFDAE2F9), onSecondaryContainer = Color(0xFF131C2B),
    tertiary = Color(0xFF705574), onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFFAD8FD), onTertiaryContainer = Color(0xFF29132E),
    surface = Color(0xFFF9F9FF), onSurface = Color(0xFF191C20), onSurfaceVariant = Color(0xFF44474E),
    outline = Color(0xFF74777F), outlineVariant = Color(0xFFC4C6D0),
    containerLowest = Color(0xFFFFFFFF), containerLow = Color(0xFFF3F3FA),
    container = Color(0xFFEDEDF4), containerHigh = Color(0xFFE7E8EE), containerHighest = Color(0xFFE2E2E9),
)

/** ec0 shape scale — deliberately larger than M3 defaults. */
private val Ec0ShapeScale = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = Ec0Shapes.chip,
    medium = Ec0Shapes.tile,
    large = Ec0Shapes.card,
    extraLarge = Ec0Shapes.hero,
)

fun resolveEc0ColorScheme(dark: Boolean, seed: Ec0Seed = Ec0Seed.STUDIO): ColorScheme = when (seed) {
    Ec0Seed.ARCHITECTURAL -> if (dark) BlueprintDark else DaylightLight
    Ec0Seed.STUDIO -> if (dark) StudioDark else StudioLight
    Ec0Seed.AMBER -> if (dark) AmberDark else AmberLight
    Ec0Seed.VIOLET -> if (dark) VioletDark else VioletLight
    Ec0Seed.TEAL -> if (dark) TealDark else TealLight
    Ec0Seed.COBALT -> if (dark) CobaltDark else CobaltLight
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun Ec0Theme(
    dark: Boolean,
    seed: Ec0Seed = Ec0Seed.STUDIO,
    dynamicColorScheme: ColorScheme? = null,
    reducedMotion: Boolean = false,
    content: @Composable () -> Unit,
) {
    val scheme = dynamicColorScheme ?: resolveEc0ColorScheme(dark = dark, seed = seed)
    val extended = semanticColorsFor(dark = dark, scheme = scheme)
    CompositionLocalProvider(
        LocalEc0Colors provides extended,
        LocalReducedMotion provides reducedMotion,
    ) {
        MaterialExpressiveTheme(
            colorScheme = scheme,
            motionScheme = MotionScheme.expressive(),
            shapes = Ec0ShapeScale,
            typography = Ec0Typography,
            content = content,
        )
    }
}

/** Extended accents — use inside a @Composable via [LocalEc0Colors.current]. */
@Composable
fun ec0Colors(): Ec0Colors = LocalEc0Colors.current

@Composable
fun protocolAccent(protocol: ec0.ui.models.ProtocolFamily): Color = when (protocol) {
    ec0.ui.models.ProtocolFamily.LOCALSEND -> ec0Colors().localSend
    ec0.ui.models.ProtocolFamily.SYNERGY -> ec0Colors().synergy
    ec0.ui.models.ProtocolFamily.KDECONNECT -> ec0Colors().kdeConnect
}
