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
/**
 * Dunkle Farben angelehnt an die Apple Human Interface Guidelines: neutrale Grau-Ebenen
 * (Hintergrund → Fläche → erhöhte Fläche), ein klarer Akzent (Systemblau, kontrastreiche
 * Variante). Text und Akzent haben auf allen Flächen mindestens 4,5 : 1 Kontrast.
 */
object AppColors {
    val background = Color(0xFF0E0E10)
    val surface = Color(0xFF1C1C1E)
    val surfaceHigh = Color(0xFF2C2C2E)
    val logoTile = Color(0xFF3A3A3C)
    val accent = Color(0xFF409CFF)
    /** Text/Symbole auf Akzentfläche (dunkel: 6,8 : 1). */
    val onAccent = Color(0xFF0E0E10)
    val text = Color(0xFFF2F2F7)
    val textDim = Color(0xFFAEAEB2)
    val warning = Color(0xFFFF9F0A)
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
            onPrimary = AppColors.onAccent,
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
