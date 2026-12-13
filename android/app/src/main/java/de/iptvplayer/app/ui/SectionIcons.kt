package de.iptvplayer.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/** Eigene Linien-Symbole (24 × 24, 2 px) für die Bereiche Live-TV, Filme, Serien. */
object SectionIcons {
    val Live: ImageVector by lazy {
        icon("live") {
            roundRect(2f, 4f, 22f, 17f)
            moveTo(8f, 21f); lineTo(16f, 21f)
            moveTo(12f, 17f); lineTo(12f, 21f)
            // Sendewellen
            moveTo(9.5f, 8.5f); quadTo(12f, 6.5f, 14.5f, 8.5f)
            moveTo(10.8f, 11f); quadTo(12f, 10f, 13.2f, 11f)
            moveTo(12f, 13.4f); lineTo(12f, 13.5f)
        }
    }

    val Movies: ImageVector by lazy {
        icon("movies") {
            roundRect(3f, 3f, 21f, 21f)
            moveTo(7.5f, 3f); lineTo(7.5f, 21f)
            moveTo(16.5f, 3f); lineTo(16.5f, 21f)
            for (y in listOf(7.5f, 12f, 16.5f)) {
                moveTo(3f, y); lineTo(7.5f, y)
                moveTo(16.5f, y); lineTo(21f, y)
            }
        }
    }

    val Series: ImageVector by lazy {
        icon("series") {
            // hinterer Bildschirm (Stapel = mehrere Folgen)
            moveTo(7f, 4f); lineTo(20f, 4f); quadTo(22f, 4f, 22f, 6f); lineTo(22f, 15f)
            roundRect(2f, 8f, 18f, 20f)
            // Play-Symbol
            moveTo(8.5f, 11.5f); lineTo(12.5f, 14f); lineTo(8.5f, 16.5f); close()
        }
    }

    fun of(s: Section): ImageVector = when (s) {
        Section.LIVE -> Live
        Section.MOVIES -> Movies
        Section.SERIES -> Series
    }

    private fun PathBuilder.roundRect(l: Float, t: Float, r: Float, b: Float, rad: Float = 2f) {
        moveTo(l + rad, t); lineTo(r - rad, t); quadTo(r, t, r, t + rad)
        lineTo(r, b - rad); quadTo(r, b, r - rad, b)
        lineTo(l + rad, b); quadTo(l, b, l, b - rad)
        lineTo(l, t + rad); quadTo(l, t, l + rad, t); close()
    }

    private fun icon(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(
            fill = null, stroke = SolidColor(Color.White), strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block,
        ).build()
}
