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

    fun of(i: HaNoticeIcon): ImageVector = when (i) {
        HaNoticeIcon.BELL -> Bell
        HaNoticeIcon.KITCHEN -> Kitchen
        HaNoticeIcon.WASHER -> Washer
    }

    private fun icon(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(
            fill = null, stroke = SolidColor(Color.White), strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block,
        ).build()
}
