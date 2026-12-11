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

/** Dunkles, ruhiges Farbschema (TV und Handy), Akzent wie im Player. */
object AppColors {
    val background = Color(0xFF0D1117)
    val surface = Color(0xFF151B23)
    val surfaceHigh = Color(0xFF222B36)
    val logoTile = Color(0xFF2A3340)
    val accent = Color(0xFF4FC3F7)
    val text = Color(0xFFE6EDF3)
    val textDim = Color(0xFF8B949E)
    val warning = Color(0xFFFFB74D)
}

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
            onPrimary = Color(0xFF00222E),
            background = AppColors.background,
            onBackground = AppColors.text,
            surface = AppColors.surface,
            onSurface = AppColors.text,
            surfaceVariant = AppColors.surfaceHigh,
            onSurfaceVariant = AppColors.textDim,
        ),
        content = content,
    )
}
