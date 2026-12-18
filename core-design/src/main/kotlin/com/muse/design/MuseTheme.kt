package com.muse.design

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontFamily

import android.app.Activity
import android.content.res.Resources
import android.graphics.Typeface
import android.graphics.fonts.Font as AndroidFont
import android.graphics.fonts.FontFamily as AndroidFamily
import androidx.compose.material3.Typography
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val InterfaceFont = FontFamily(
    Font(R.font.poppins_regular),
    Font(R.font.poppins_semibold, FontWeight.SemiBold),
)


// Compose's font list matches weights, not Unicode ranges. Android can fall back
// by glyph from Lora to Noto Serif SC and then to the device's other scripts.
private fun readingTypeface(resources: Resources): FontFamily {
    if (android.os.Build.VERSION.SDK_INT < 29) return FontFamily(resources.getFont(R.font.noto_serif_sc))
    fun family(resource: Int) = AndroidFamily.Builder(AndroidFont.Builder(resources, resource).build()).build()
    return FontFamily(Typeface.CustomFallbackBuilder(family(R.font.lora))
        .addCustomFallback(family(R.font.noto_serif_sc))
        .setSystemFallback("serif")
        .build())
}

private val interfaceTypography = Typography().run {
    copy(
        headlineSmall = headlineSmall.copy(fontFamily = InterfaceFont, fontWeight = FontWeight.SemiBold),
        titleLarge = titleLarge.copy(fontFamily = InterfaceFont, fontWeight = FontWeight.SemiBold),
        titleMedium = titleMedium.copy(fontFamily = InterfaceFont, fontWeight = FontWeight.SemiBold),
        bodyLarge = bodyLarge.copy(fontFamily = InterfaceFont, letterSpacing = 0.sp),
        bodyMedium = bodyMedium.copy(fontFamily = InterfaceFont, letterSpacing = 0.sp),
        bodySmall = bodySmall.copy(fontFamily = InterfaceFont),
        labelLarge = labelLarge.copy(fontFamily = InterfaceFont, fontWeight = FontWeight.Medium),
        labelMedium = labelMedium.copy(fontFamily = InterfaceFont),
        labelSmall = labelSmall.copy(fontFamily = InterfaceFont),
    )
}

data class MuseStyle(
    val isClaude: Boolean = false,
    val brandSerif: FontFamily = FontFamily.Default,
    val accentGradient: Brush = Brush.horizontalGradient(listOf(Color(0xFFD97757), Color(0xFFE89D77))),
)

val LocalPalette = staticCompositionLocalOf { ClaudeLight }
val LocalMuseStyle = staticCompositionLocalOf { MuseStyle() }

val MuseRadius = 20.dp

@Composable
fun MuseTheme(
    mode: MuseThemeMode = MuseThemeMode.ClaudeLight,
    content: @Composable () -> Unit,
) {
    val darkSystem = isSystemInDarkTheme()
    val palette = paletteFor(mode, darkSystem)
    val isClaude = palette == ClaudeLight || palette == ClaudeDark
    val view = LocalView.current
    val reading = produceState<FontFamily>(FontFamily.Serif, isClaude) {
        if (isClaude) value = withContext(Dispatchers.IO) { readingTypeface(view.resources) }
    }
    SideEffect {
        (view.context as? Activity)?.window?.let { window ->
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = !palette.dark
                isAppearanceLightNavigationBars = !palette.dark
            }
        }
    }
    val museStyle = MuseStyle(
        isClaude = isClaude,
        brandSerif = if (isClaude) reading.value else FontFamily.Default,
        accentGradient = if (isClaude) {
            Brush.horizontalGradient(listOf(Color(0xFFD97757), Color(0xFFE89D77)))
        } else {
            Brush.horizontalGradient(listOf(palette.mauve, palette.lavender))
        },
    )
    val scheme = if (palette.dark) {
        darkColorScheme(
            primary = palette.mauve,
            onPrimary = palette.crust,
            secondary = palette.lavender,
            onSecondary = palette.crust,
            tertiary = palette.teal,
            background = palette.crust,
            onBackground = palette.text,
            surface = palette.base,
            onSurface = palette.text,
            surfaceVariant = palette.surface0,
            onSurfaceVariant = palette.subtext0,
            error = palette.red,
            onError = palette.crust,
            outline = palette.surface1,
            outlineVariant = palette.surface0,
            inverseSurface = palette.text,
            inverseOnSurface = palette.crust,
        )
    } else {
        lightColorScheme(
            primary = palette.mauve,
            onPrimary = if (isClaude) palette.text else Color.White,
            secondary = palette.lavender,
            onSecondary = Color.White,
            tertiary = palette.teal,
            background = palette.crust,
            onBackground = palette.text,
            surface = palette.base,
            onSurface = palette.text,
            surfaceVariant = palette.surface0,
            onSurfaceVariant = palette.subtext0,
            error = palette.red,
            onError = Color.White,
            outline = palette.surface1,
            outlineVariant = palette.surface0,
            inverseSurface = palette.text,
            inverseOnSurface = palette.base,
        )
    }
    CompositionLocalProvider(
        LocalPalette provides palette,
        LocalMuseStyle provides museStyle,
    ) {
        MaterialTheme(colorScheme = scheme, typography = if (isClaude) interfaceTypography else MaterialTheme.typography, content = content)
    }
}
