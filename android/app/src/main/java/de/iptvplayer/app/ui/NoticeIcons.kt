package de.iptvplayer.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import de.iptvplayer.core.HaNoticeIcon

object NoticeIcons {
    private val Bell: ImageVector by lazy {
        icon("bell") {
            moveTo(6f, 16f); lineTo(6f, 10f); arcTo(6f, 6f, 0f, false, true, 18f, 10f); lineTo(18f, 16f)
            lineTo(20f, 18f); lineTo(4f, 18f); close()
            moveTo(10f, 21f); lineTo(14f, 21f)
        }
    }

    private val Kitchen: ImageVector by lazy {
        icon("kitchen") {
            moveTo(4f, 3f); lineTo(4f, 7f); quadTo(4f, 10f, 7f, 10f); quadTo(10f, 10f, 10f, 7f); lineTo(10f, 3f)
            moveTo(7f, 3f); lineTo(7f, 21f)
            moveTo(18f, 21f); lineTo(18f, 3f); quadTo(14f, 5f, 14f, 11f); lineTo(14f, 14f); lineTo(18f, 14f)
        }
    }

    private val Washer: ImageVector by lazy {
        icon("washer") {
            moveTo(6f, 3f); lineTo(18f, 3f); quadTo(20f, 3f, 20f, 5f); lineTo(20f, 19f); quadTo(20f, 21f, 18f, 21f)
            lineTo(6f, 21f); quadTo(4f, 21f, 4f, 19f); lineTo(4f, 5f); quadTo(4f, 3f, 6f, 3f); close()
            moveTo(8f, 14f); arcTo(4f, 4f, 0f, true, true, 16f, 14f); arcTo(4f, 4f, 0f, true, true, 8f, 14f); close()
            moveTo(8f, 6.5f); lineTo(8.1f, 6.5f)
            moveTo(11f, 6.5f); lineTo(11.1f, 6.5f)
        }
    }

    private val Heating: ImageVector by lazy {
        icon("heating") {
            moveTo(14f, 14.8f); lineTo(14f, 5f); arcTo(2f, 2f, 0f, false, false, 10f, 5f); lineTo(10f, 14.8f)
            arcTo(4f, 4f, 0f, true, false, 14f, 14.8f); close()
            moveTo(12f, 9f); lineTo(12f, 18f)
        }
    }

    private val Door: ImageVector by lazy {
        icon("door") {
            moveTo(6f, 21f); lineTo(6f, 4f); quadTo(6f, 3f, 7f, 3f); lineTo(17f, 3f); quadTo(18f, 3f, 18f, 4f); lineTo(18f, 21f)
            moveTo(3f, 21f); lineTo(21f, 21f)
            moveTo(14f, 12f); lineTo(14.1f, 12f)
        }
    }

    private val Light: ImageVector by lazy {
        icon("light") {
            moveTo(9f, 16f); arcTo(6f, 6f, 0f, true, true, 15f, 16f); lineTo(15f, 18f); lineTo(9f, 18f); close()
            moveTo(10f, 21f); lineTo(14f, 21f)
        }
    }

    private val Package: ImageVector by lazy {
        icon("package") {
            moveTo(12f, 3f); lineTo(20f, 7.5f); lineTo(20f, 16.5f); lineTo(12f, 21f); lineTo(4f, 16.5f); lineTo(4f, 7.5f); close()
            moveTo(4f, 7.5f); lineTo(12f, 12f); lineTo(20f, 7.5f)
            moveTo(12f, 12f); lineTo(12f, 21f)
        }
    }

    private val Camera: ImageVector by lazy {
        icon("camera") {
            moveTo(3f, 7f); lineTo(15f, 7f); lineTo(15f, 17f); lineTo(3f, 17f); close()
            moveTo(15f, 11f); lineTo(21f, 8f); lineTo(21f, 16f); lineTo(15f, 13f)
        }
    }

    private val Warning: ImageVector by lazy {
        icon("warning") {
            moveTo(12f, 4f); lineTo(21f, 20f); lineTo(3f, 20f); close()
            moveTo(12f, 10f); lineTo(12f, 14f)
            moveTo(12f, 17f); lineTo(12.1f, 17f)
        }
    }

    fun of(i: HaNoticeIcon): ImageVector = when (i) {
        HaNoticeIcon.BELL -> Bell
        HaNoticeIcon.KITCHEN -> Kitchen
        HaNoticeIcon.WASHER -> Washer
        HaNoticeIcon.HEATING -> Heating
        HaNoticeIcon.DOOR -> Door
        HaNoticeIcon.LIGHT -> Light
        HaNoticeIcon.PACKAGE -> Package
        HaNoticeIcon.CAMERA -> Camera
        HaNoticeIcon.WARNING -> Warning
    }

    private fun icon(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(
            fill = null, stroke = SolidColor(Color.White), strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block,
        ).build()
}
