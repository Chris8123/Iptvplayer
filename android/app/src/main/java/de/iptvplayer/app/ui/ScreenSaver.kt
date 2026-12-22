package de.iptvplayer.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.mutableStateOf
import de.iptvplayer.app.R
import kotlin.math.roundToInt

internal const val SCREENSAVER_IDLE_MS = 5 * 60 * 1000L
internal const val SCREENSAVER_KEEP_AWAKE_MS = 65 * 60 * 1000L

@Composable
internal fun ScreenSaver() {
    var area by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val logo = with(density) { 120.dp.toPx() }
    var x by remember { mutableFloatStateOf(40f) }
    var y by remember { mutableFloatStateOf(40f) }
    val speed = with(density) { 90.dp.toPx() }
    var vx by remember { mutableFloatStateOf(speed) }
    var vy by remember { mutableFloatStateOf(speed * 0.7f) }

    LaunchedEffect(area) {
        if (area == IntSize.Zero) return@LaunchedEffect
        val maxX = (area.width - logo).coerceAtLeast(1f)
        val maxY = (area.height - logo).coerceAtLeast(1f)
        x = x.coerceIn(0f, maxX)
        y = y.coerceIn(0f, maxY)
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            val dt = ((now - last).coerceIn(0, 100)) / 1000f
            last = now
            x += vx * dt
            y += vy * dt
            if (x <= 0f) { x = 0f; vx = kotlin.math.abs(vx) }
            if (x >= maxX) { x = maxX; vx = -kotlin.math.abs(vx) }
            if (y <= 0f) { y = 0f; vy = kotlin.math.abs(vy) }
            if (y >= maxY) { y = maxY; vy = -kotlin.math.abs(vy) }
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black).onSizeChanged { area = it }) {
        Box(
            Modifier.offset { IntOffset(x.roundToInt(), y.roundToInt()) }
                .size(with(density) { logo.toDp() })
                .clip(RoundedCornerShape(22.dp)),
        ) {
            Image(painterResource(R.drawable.ic_launcher_background), null, Modifier.fillMaxSize())
            Image(painterResource(R.drawable.ic_launcher_foreground), null, Modifier.fillMaxSize())
        }
    }
}
