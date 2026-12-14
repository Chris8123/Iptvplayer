package de.iptvplayer.app.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import android.content.res.Configuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

enum class ThemeVariant(
    val id: String,
    val label: String,
    val note: String,
    val glass: Boolean,
    val background: Color,
    val backdropTop: Color,
    val glowA: Color,
    val glowB: Color,
    val surface: Color,
    val surfaceHigh: Color,
    val solid: Color,
    val solidHigh: Color,
    val logoTile: Color,
    val accent: Color,
    val onAccent: Color,
    val text: Color,
    val textDim: Color,
    val warning: Color,
    val border: Color,
) {
    CLASSIC(
        "classic", "Klassisch dunkel", "Ruhige Grautöne ohne Effekte", false,
        Color(0xFF0E0E10), Color(0xFF1A1A1E), Color.Transparent, Color.Transparent,
        Color(0xFF1C1C1E), Color(0xFF2C2C2E), Color(0xFF1C1C1E), Color(0xFF2C2C2E), Color(0xFF3A3A3C),
        Color(0xFF409CFF), Color(0xFF0E0E10), Color(0xFFF2F2F7), Color(0xFFAEAEB2), Color(0xFFFF9F0A), Color.Transparent,
    ),
    GLASS_NIGHT(
        "glass_night", "Glas Nacht", "Blau-violetter Verlauf mit durchscheinenden Flächen", true,
        Color(0xFF0A0E1F), Color(0xFF161C42), Color(0x294A6CF7), Color(0x249B5CF6),
        Color(0x0FFFFFFF), Color(0x1CFFFFFF), Color(0xFF141A36), Color(0xFF1E2650), Color(0x26FFFFFF),
        Color(0xFF8CC4FF), Color(0xFF0A0E1F), Color(0xFFF5F7FF), Color(0xFFC5CBE3), Color(0xFFFFB454), Color(0x2EFFFFFF),
    ),
    GLASS_AURORA(
        "glass_aurora", "Glas Aurora", "Türkis und Magenta mit durchscheinenden Flächen", true,
        Color(0xFF071A1C), Color(0xFF0C3033), Color(0x2422D3B0), Color(0x1FD946EF),
        Color(0x0FFFFFFF), Color(0x1CFFFFFF), Color(0xFF0F2A2D), Color(0xFF183F43), Color(0x26FFFFFF),
        Color(0xFF6FF0DA), Color(0xFF071A1C), Color(0xFFF2FBFA), Color(0xFFBCD6D3), Color(0xFFFFB454), Color(0x2EFFFFFF),
    ),
    GLASS_GRAPHITE(
        "glass_graphite", "Glas Graphit", "Neutrales Grau mit blauem Schimmer", true,
        Color(0xFF0F0F12), Color(0xFF1E1E23), Color(0x12FFFFFF), Color(0x24409CFF),
        Color(0x0FFFFFFF), Color(0x1CFFFFFF), Color(0xFF1E1E23), Color(0xFF2C2C31), Color(0x26FFFFFF),
        Color(0xFF78B8FF), Color(0xFF0F0F12), Color(0xFFF5F5F7), Color(0xFFC2C2CA), Color(0xFFFF9F0A), Color(0x2EFFFFFF),
    );

    companion object {
        val default = CLASSIC
        fun fromId(id: String?): ThemeVariant = entries.firstOrNull { it.id == id } ?: default
    }
}

object AppColors {
    var variant by mutableStateOf(ThemeVariant.default)
    val background: Color get() = variant.background
    val surface: Color get() = variant.surface
    val surfaceHigh: Color get() = variant.surfaceHigh
    val solid: Color get() = variant.solid
    val solidHigh: Color get() = variant.solidHigh
    val logoTile: Color get() = variant.logoTile
    val accent: Color get() = variant.accent
    val onAccent: Color get() = variant.onAccent
    val text: Color get() = variant.text
    val textDim: Color get() = variant.textDim
    val warning: Color get() = variant.warning
    val border: Color get() = variant.border
}

fun Modifier.themeBackdrop(): Modifier = drawBehind {
    val v = AppColors.variant
    drawRect(Brush.verticalGradient(listOf(v.backdropTop, v.background)))
    if (v.glass) {
        val r = maxOf(size.width, size.height) * 0.65f
        drawRect(Brush.radialGradient(listOf(v.glowA, Color.Transparent), center = Offset(size.width * 0.10f, size.height * 0.05f), radius = r))
        drawRect(Brush.radialGradient(listOf(v.glowB, Color.Transparent), center = Offset(size.width * 0.92f, size.height * 0.98f), radius = r))
    }
}

fun Modifier.glassPanel(radius: Dp = 20.dp, padding: Dp = 8.dp): Modifier {
    if (!AppColors.variant.glass) return this
    val shape = RoundedCornerShape(radius)
    return this.clip(shape).background(AppColors.surface).border(1.dp, AppColors.border, shape).padding(padding)
}

fun Modifier.glassBorder(shape: Shape): Modifier = if (AppColors.variant.glass) border(1.dp, AppColors.border, shape) else this

/**
 * Handys zeigen alles verkleinert (Schrift, Zeilen, Logos, Knöpfe), damit im Querformat
 * genug Zeilen passen; Fire TV/Tablets bleiben unverändert. Wirkt über die Dichte, also
 * auf alle Größenangaben gleichmäßig.
 */
const val PHONE_SCALE = 0.72f

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    val cfg = LocalConfiguration.current
    val tv = (cfg.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    val phone = !tv && cfg.smallestScreenWidthDp < 600
    val d = LocalDensity.current
    CompositionLocalProvider(LocalDensity provides if (phone) Density(d.density * PHONE_SCALE, d.fontScale) else d) {
        Themed(content)
    }
}

@Composable
private fun Themed(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = AppColors.accent,
            onPrimary = AppColors.onAccent,
            background = AppColors.background,
            onBackground = AppColors.text,
            surface = AppColors.solid,
            onSurface = AppColors.text,
            surfaceVariant = AppColors.solidHigh,
            onSurfaceVariant = AppColors.textDim,
        ),
        content = content,
    )
}
