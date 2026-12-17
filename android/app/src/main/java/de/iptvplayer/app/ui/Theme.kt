package de.iptvplayer.app.ui

import de.iptvplayer.app.R
import de.iptvplayer.app.str
import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import android.app.Activity
import android.content.res.Configuration
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

enum class ThemeVariant(
    val id: String,
    @StringRes val labelRes: Int,
    @StringRes val noteRes: Int,
    val dark: Boolean,
    val radius: Float,
    val background: Color,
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
    val guideBlock: Color,
    val guideLive: Color,
    val guideRowSelected: Color,
    val guideNow: Color,
) {
    CLASSIC(
        "classic", R.string.classic_dark, R.string.calm_greys_rounded_surfaces, true, 1f,
        Color(0xFF0E0E10), Color(0xFF1C1C1E), Color(0xFF2C2C2E), Color(0xFF1C1C1E), Color(0xFF2C2C2E), Color(0xFF3A3A3C),
        Color(0xFF409CFF), Color(0xFF0E0E10), Color(0xFFF2F2F7), Color(0xFFAEAEB2), Color(0xFFFF9F0A), Color.Transparent,
        Color(0xFF232326), Color(0xFF1E2F47), Color(0xFF2A3A52), Color(0xFFFF453A),
    ),
    CINEMA(
        "cinema", R.string.theme_cinema, R.string.oled_black_orange_accent_round, true, 2.2f,
        Color(0xFF000000), Color(0xFF141414), Color(0xFF242424), Color(0xFF141414), Color(0xFF242424), Color(0xFF2E2E2E),
        Color(0xFFFF6A3D), Color(0xFF150600), Color(0xFFF5F5F7), Color(0xFFA0A0A6), Color(0xFFFFB454), Color(0xFF2A2A2A),
        Color(0xFF181818), Color(0xFF2B1D17), Color(0xFF3A241A), Color(0xFFFF6A3D),
    ),
    LIGHT(
        "light", R.string.light, R.string.light_apple_style_design_with, false, 1.2f,
        Color(0xFFF2F2F7), Color(0xFFFFFFFF), Color(0xFFE5E5EA), Color(0xFFFFFFFF), Color(0xFFE5E5EA), Color(0xFFD1D1D6),
        Color(0xFF0A5FD6), Color(0xFFFFFFFF), Color(0xFF111114), Color(0xFF63636B), Color(0xFFB25E00), Color(0xFFD8D8DE),
        Color(0xFFFFFFFF), Color(0xFFDCE8FF), Color(0xFFCFE0FF), Color(0xFFD70015),
    ),
    PRO(
        "pro", R.string.theme_pro, R.string.dense_and_compact_slate_blue, true, 0.5f,
        Color(0xFF11151B), Color(0xFF1A2029), Color(0xFF242C38), Color(0xFF1A2029), Color(0xFF242C38), Color(0xFF2E3846),
        Color(0xFF19C3A6), Color(0xFF04201B), Color(0xFFE6EBF2), Color(0xFF8A96A8), Color(0xFFFFB454), Color(0xFF2B3441),
        Color(0xFF1D2430), Color(0xFF14323A), Color(0xFF1B4A50), Color(0xFFFF5A5F),
    );

    val label: String get() = str(labelRes)
    val note: String get() = str(noteRes)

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

fun themeShape(dp: Int): RoundedCornerShape = RoundedCornerShape((dp * AppColors.variant.radius).dp)

fun Modifier.themeBackdrop(): Modifier = background(AppColors.background)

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
    val dark = AppColors.variant.dark
    val scheme = if (dark) {
        darkColorScheme(
            primary = AppColors.accent, onPrimary = AppColors.onAccent, background = AppColors.background, onBackground = AppColors.text,
            surface = AppColors.solid, onSurface = AppColors.text, surfaceVariant = AppColors.solidHigh, onSurfaceVariant = AppColors.textDim,
        )
    } else {
        lightColorScheme(
            primary = AppColors.accent, onPrimary = AppColors.onAccent, background = AppColors.background, onBackground = AppColors.text,
            surface = AppColors.solid, onSurface = AppColors.text, surfaceVariant = AppColors.solidHigh, onSurfaceVariant = AppColors.textDim,
        )
    }
    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window
        if (window != null) {
            val c = WindowCompat.getInsetsController(window, view)
            c.isAppearanceLightStatusBars = !dark
            c.isAppearanceLightNavigationBars = !dark
        }
    }
    MaterialTheme(colorScheme = scheme, content = content)
}
