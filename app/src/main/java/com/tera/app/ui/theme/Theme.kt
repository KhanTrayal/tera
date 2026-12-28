package com.tera.app.ui.theme

import android.provider.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Typography
import androidx.compose.material3.lightColorScheme
import androidx.compose.material.ripple.RippleAlpha
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.tera.app.R

/**
 * Tera 2.0 Strict Monochrome Archival Paper + 1 Surgical Accent (#DC3E26) Palette.
 * Synced 1:1 with Affinity 00_Design_System.
 */
object TeraPalette {
    val Ground = Color(0xFFF5F4F0)       // Matte Alabaster
    val Surface = Color(0xFFFFFFFF)      // Pure White Sheet
    val Stone = Color(0xFFEBE9E3)        // Secondary buttons, off-switch, queued bubble
    val Hairline = Color(0xFFE2E0DA)     // 1dp flush dividers
    val BorderStrong = Color(0xFFC4C1B9)

    val Ink = Color(0xFF121211)          // Obsidian primary text, own bubbles, primary CTAs
    val Graphite = Color(0xFF5E5D59)     // Secondary copy
    val Muted = Color(0xFF989690)        // Metadata, inactive icons

    val Signal = Color(0xFFDC3E26)       // Signal Vermilion (Nearby beacon, scan beam, active nearby switch)
    val Wash = Color(0xFFF9EBE8)         // Sweep trail & beacon halo only

    val Online = Color(0xFF2A7A58)       // Jade 5dp relay tick
    val Queued = Color(0xFFB07624)       // Ochre 5dp queued tick

    val AvatarSwatches = listOf("#121211", "#5E5D59", "#DC3E26", "#EBE9E3")

    fun parseHex(hex: String, fallback: Color = Ink): Color = try {
        Color(android.graphics.Color.parseColor(hex))
    } catch (_: Exception) {
        fallback
    }
}

val NewsreaderFamily = FontFamily(
    Font(R.font.newsreader_light, FontWeight.Light, FontStyle.Normal),
    Font(R.font.newsreader_light_italic, FontWeight.Light, FontStyle.Italic),
    Font(R.font.newsreader_regular, FontWeight.Normal, FontStyle.Normal),
    Font(R.font.newsreader_italic, FontWeight.Normal, FontStyle.Italic)
)

val InterFamily = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal, FontStyle.Normal),
    Font(R.font.inter_medium, FontWeight.Medium, FontStyle.Normal),
    Font(R.font.inter_semibold, FontWeight.SemiBold, FontStyle.Normal)
)

val MonoFamily = FontFamily(
    Font(R.font.cascadia_mono, FontWeight.Normal, FontStyle.Normal)
)

val TeraTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = NewsreaderFamily,
        fontWeight = FontWeight.Light,
        fontSize = 36.sp,
        lineHeight = 41.sp,
        letterSpacing = (-0.4).sp,
        color = TeraPalette.Ink
    ),
    headlineMedium = TextStyle(
        fontFamily = NewsreaderFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.2).sp,
        color = TeraPalette.Ink
    ),
    headlineSmall = TextStyle(
        fontFamily = NewsreaderFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 24.sp,
        lineHeight = 29.sp,
        letterSpacing = (-0.1).sp,
        color = TeraPalette.Ink
    ),
    titleMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        color = TeraPalette.Ink
    ),
    bodyLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp,
        color = TeraPalette.Ink
    ),
    bodyMedium = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        color = TeraPalette.Graphite
    ),
    labelLarge = TextStyle(
        fontFamily = InterFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 13.5.sp,
        lineHeight = 18.sp,
        color = TeraPalette.Ink
    ),
    labelSmall = TextStyle(
        fontFamily = MonoFamily,
        fontWeight = FontWeight.Normal,
        fontSize = 10.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.6.sp,
        color = TeraPalette.Muted
    )
)

private val TeraLightColorScheme = lightColorScheme(
    primary = TeraPalette.Ink,
    onPrimary = TeraPalette.Surface,
    secondary = TeraPalette.Signal,
    onSecondary = TeraPalette.Surface,
    background = TeraPalette.Ground,
    onBackground = TeraPalette.Ink,
    surface = TeraPalette.Surface,
    onSurface = TeraPalette.Ink,
    surfaceVariant = TeraPalette.Stone,
    onSurfaceVariant = TeraPalette.Graphite,
    outline = TeraPalette.Hairline,
    outlineVariant = TeraPalette.BorderStrong
)

@OptIn(ExperimentalMaterial3Api::class)
private val TeraRippleConfig = RippleConfiguration(
    color = TeraPalette.Ink,
    rippleAlpha = RippleAlpha(
        draggedAlpha = 0.08f,
        focusedAlpha = 0.06f,
        hoveredAlpha = 0.04f,
        pressedAlpha = 0.06f
    )
)

val LocalAnimationsEnabled = staticCompositionLocalOf { true }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeraTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val animEnabled = remember(context) {
        try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) > 0f
        } catch (_: Exception) {
            true
        }
    }
    MaterialTheme(
        colorScheme = TeraLightColorScheme,
        typography = TeraTypography
    ) {
        CompositionLocalProvider(
            LocalRippleConfiguration provides TeraRippleConfig,
            LocalAnimationsEnabled provides animEnabled,
            content = content
        )
    }
}
