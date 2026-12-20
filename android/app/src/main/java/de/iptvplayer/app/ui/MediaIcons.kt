package de.iptvplayer.app.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

object MediaIcons {
    val Media: ImageVector by lazy {
        stroke("media") {
            box(3f, 5f, 21f, 19f)
            moveTo(3f, 15f); lineTo(8f, 10f); lineTo(13f, 15f); lineTo(16f, 12f); lineTo(21f, 16f)
            moveTo(16.5f, 8.2f); lineTo(16.6f, 8.3f)
        }
    }
    val Folder: ImageVector by lazy {
        stroke("folder") {
            moveTo(3f, 7f); lineTo(3f, 18f); quadTo(3f, 19f, 4f, 19f); lineTo(20f, 19f); quadTo(21f, 19f, 21f, 18f)
            lineTo(21f, 9f); quadTo(21f, 8f, 20f, 8f); lineTo(11f, 8f); lineTo(9f, 5.5f); lineTo(4f, 5.5f); quadTo(3f, 5.5f, 3f, 6.5f); close()
        }
    }
    val Photo: ImageVector by lazy {
        stroke("photo") {
            box(3f, 4f, 21f, 20f)
            moveTo(3f, 16f); lineTo(9f, 10f); lineTo(14f, 15f); lineTo(17f, 12f); lineTo(21f, 16f)
            moveTo(15.5f, 8f); lineTo(15.6f, 8.1f)
        }
    }
    val Music: ImageVector by lazy {
        stroke("music") {
            moveTo(9f, 18f); lineTo(9f, 5f); lineTo(19f, 3f); lineTo(19f, 16f)
            moveTo(9f, 18f); quadTo(9f, 21f, 6f, 21f); quadTo(3.5f, 21f, 3.5f, 18.5f); quadTo(3.5f, 16.5f, 6f, 16.5f); quadTo(9f, 16.5f, 9f, 18f)
            moveTo(19f, 16f); quadTo(19f, 19f, 16f, 19f); quadTo(13.5f, 19f, 13.5f, 16.5f); quadTo(13.5f, 14.5f, 16f, 14.5f); quadTo(19f, 14.5f, 19f, 16f)
        }
    }
    val Pause: ImageVector by lazy { fill("pause") { box(6f, 5f, 10f, 19f); box(14f, 5f, 18f, 19f) } }
    val Play: ImageVector by lazy { fill("play") { moveTo(7f, 4.5f); lineTo(19f, 12f); lineTo(7f, 19.5f); close() } }
    val SkipNext: ImageVector by lazy {
        fill("next") { moveTo(5f, 5f); lineTo(15f, 12f); lineTo(5f, 19f); close(); box(16.5f, 5f, 19f, 19f) }
    }
    val SkipPrev: ImageVector by lazy {
        fill("prev") { moveTo(19f, 5f); lineTo(9f, 12f); lineTo(19f, 19f); close(); box(5f, 5f, 7.5f, 19f) }
    }
    val Rewind: ImageVector by lazy {
        fill("rew") { moveTo(11.5f, 6f); lineTo(3f, 12f); lineTo(11.5f, 18f); close(); moveTo(21f, 6f); lineTo(12.5f, 12f); lineTo(21f, 18f); close() }
    }
    val Forward: ImageVector by lazy {
        fill("fwd") { moveTo(12.5f, 6f); lineTo(21f, 12f); lineTo(12.5f, 18f); close(); moveTo(3f, 6f); lineTo(11.5f, 12f); lineTo(3f, 18f); close() }
    }
    val Speed: ImageVector by lazy {
        stroke("speed") {
            moveTo(4f, 17f); quadTo(2f, 12f, 5f, 8f); quadTo(8f, 4f, 12f, 4f); quadTo(16f, 4f, 19f, 8f); quadTo(22f, 12f, 20f, 17f)
            moveTo(12f, 14f); lineTo(16f, 9f)
        }
    }
    val Subtitles: ImageVector by lazy {
        stroke("subs") { box(3f, 5f, 21f, 19f); moveTo(7f, 12f); lineTo(11f, 12f); moveTo(13.5f, 12f); lineTo(17f, 12f); moveTo(7f, 15.5f); lineTo(14f, 15.5f) }
    }
    val Audio: ImageVector by lazy {
        stroke("audio") {
            moveTo(4f, 9.5f); lineTo(8f, 9.5f); lineTo(13f, 5f); lineTo(13f, 19f); lineTo(8f, 14.5f); lineTo(4f, 14.5f); close()
            moveTo(16f, 9f); quadTo(18f, 12f, 16f, 15f); moveTo(18.5f, 6.5f); quadTo(22f, 12f, 18.5f, 17.5f)
        }
    }
    val Repeat: ImageVector by lazy {
        stroke("repeat") {
            moveTo(4f, 11f); lineTo(4f, 9f); quadTo(4f, 7f, 6f, 7f); lineTo(19f, 7f); moveTo(16f, 4f); lineTo(19f, 7f); lineTo(16f, 10f)
            moveTo(20f, 13f); lineTo(20f, 15f); quadTo(20f, 17f, 18f, 17f); lineTo(5f, 17f); moveTo(8f, 14f); lineTo(5f, 17f); lineTo(8f, 20f)
        }
    }
    val Shuffle: ImageVector by lazy {
        stroke("shuffle") {
            moveTo(3f, 7f); lineTo(7f, 7f); quadTo(9f, 7f, 10.5f, 9f); lineTo(13.5f, 15f); quadTo(15f, 17f, 17f, 17f); lineTo(20f, 17f)
            moveTo(17.5f, 14.5f); lineTo(20f, 17f); lineTo(17.5f, 19.5f)
            moveTo(3f, 17f); lineTo(7f, 17f); quadTo(9f, 17f, 10f, 15.8f); moveTo(14f, 8.2f); quadTo(15f, 7f, 17f, 7f); lineTo(20f, 7f)
            moveTo(17.5f, 4.5f); lineTo(20f, 7f); lineTo(17.5f, 9.5f)
        }
    }
    val Queue: ImageVector by lazy {
        stroke("queue") { moveTo(3f, 6f); lineTo(15f, 6f); moveTo(3f, 11f); lineTo(15f, 11f); moveTo(3f, 16f); lineTo(10f, 16f); moveTo(16f, 14f); lineTo(21f, 17f); lineTo(16f, 20f); close() }
    }
    val ZoomIn: ImageVector by lazy {
        stroke("zin") {
            moveTo(10.5f, 4f); quadTo(17f, 4f, 17f, 10.5f); quadTo(17f, 17f, 10.5f, 17f); quadTo(4f, 17f, 4f, 10.5f); quadTo(4f, 4f, 10.5f, 4f)
            moveTo(15.5f, 15.5f); lineTo(21f, 21f); moveTo(7.5f, 10.5f); lineTo(13.5f, 10.5f); moveTo(10.5f, 7.5f); lineTo(10.5f, 13.5f)
        }
    }
    val ZoomOut: ImageVector by lazy {
        stroke("zout") {
            moveTo(10.5f, 4f); quadTo(17f, 4f, 17f, 10.5f); quadTo(17f, 17f, 10.5f, 17f); quadTo(4f, 17f, 4f, 10.5f); quadTo(4f, 4f, 10.5f, 4f)
            moveTo(15.5f, 15.5f); lineTo(21f, 21f); moveTo(7.5f, 10.5f); lineTo(13.5f, 10.5f)
        }
    }
    val Rotate: ImageVector by lazy {
        stroke("rotate") { moveTo(20f, 12f); quadTo(20f, 20f, 12f, 20f); quadTo(4f, 20f, 4f, 12f); quadTo(4f, 4f, 12f, 4f); lineTo(16f, 4f); moveTo(13f, 1f); lineTo(16.5f, 4f); lineTo(13f, 7f) }
    }
    val Grid: ImageVector by lazy { stroke("grid") { box(4f, 4f, 10.5f, 10.5f); box(13.5f, 4f, 20f, 10.5f); box(4f, 13.5f, 10.5f, 20f); box(13.5f, 13.5f, 20f, 20f) } }
    val Rows: ImageVector by lazy {
        stroke("rows") { moveTo(8f, 6f); lineTo(20f, 6f); moveTo(8f, 12f); lineTo(20f, 12f); moveTo(8f, 18f); lineTo(20f, 18f); moveTo(4f, 6f); lineTo(4.1f, 6f); moveTo(4f, 12f); lineTo(4.1f, 12f); moveTo(4f, 18f); lineTo(4.1f, 18f) }
    }
    val Network: ImageVector by lazy {
        stroke("network") { box(3f, 4f, 21f, 10f); box(3f, 14f, 21f, 20f); moveTo(7f, 7f); lineTo(7.1f, 7f); moveTo(7f, 17f); lineTo(7.1f, 17f) }
    }
    val Device: ImageVector by lazy {
        stroke("device") { box(7f, 2.5f, 17f, 21.5f); moveTo(11f, 18.5f); lineTo(13f, 18.5f) }
    }
    val Sort: ImageVector by lazy {
        stroke("sort") { moveTo(7f, 4f); lineTo(7f, 20f); moveTo(3.5f, 16.5f); lineTo(7f, 20f); lineTo(10.5f, 16.5f); moveTo(17f, 20f); lineTo(17f, 4f); moveTo(13.5f, 7.5f); lineTo(17f, 4f); lineTo(20.5f, 7.5f) }
    }
    val Slideshow: ImageVector by lazy {
        stroke("slides") { box(3f, 5f, 21f, 19f); moveTo(10f, 9f); lineTo(15f, 12f); lineTo(10f, 15f); close() }
    }

    private fun PathBuilder.box(l: Float, t: Float, r: Float, b: Float, rad: Float = 1.5f) {
        moveTo(l + rad, t); lineTo(r - rad, t); quadTo(r, t, r, t + rad); lineTo(r, b - rad); quadTo(r, b, r - rad, b)
        lineTo(l + rad, b); quadTo(l, b, l, b - rad); lineTo(l, t + rad); quadTo(l, t, l + rad, t); close()
    }

    private fun stroke(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(
            fill = null, stroke = SolidColor(Color.White), strokeLineWidth = 2f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round, pathBuilder = block,
        ).build()

    private fun fill(name: String, block: PathBuilder.() -> Unit) =
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).path(fill = SolidColor(Color.White), pathBuilder = block).build()
}
