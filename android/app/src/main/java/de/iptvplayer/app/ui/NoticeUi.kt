package de.iptvplayer.app.ui

import de.iptvplayer.app.R
import de.iptvplayer.app.str
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.ha.HaCountdown
import de.iptvplayer.app.ha.HaNotice
import de.iptvplayer.app.ha.HomeAssistant
import java.util.Locale
import kotlinx.coroutines.delay

private const val RING_SECS = 120

@Composable
fun NoticeOverlay(ha: HomeAssistant) {
    val current by ha.notice.collectAsStateWithLifecycle()

    var shown by remember { mutableStateOf<HaNotice?>(null) }
    current?.let { shown = it }
    LaunchedEffect(current?.id) {
        val n = current ?: return@LaunchedEffect
        delay(n.seconds * 1000L)
        ha.dismissNotice(n.id)
    }
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp), contentAlignment = Alignment.TopEnd) {
        AnimatedVisibility(
            visible = current != null,
            enter = slideInHorizontally { it / 2 } + fadeIn(),
            exit = slideOutHorizontally { it / 2 } + fadeOut(),
        ) {
            shown?.let { NoticeCard(it) }
        }
    }
}

@Composable
private fun NoticeCard(n: HaNotice) {
    val shape = themeShape(12)
    Column(
        Modifier.then(if (n.image != null) Modifier.width(400.dp) else Modifier.widthIn(max = 400.dp))
            .clip(shape)
            .background(AppColors.solid.copy(alpha = 0.96f))
            .border(1.dp, AppColors.border, shape)
            .padding(14.dp),
    ) {
        n.image?.let { bmp ->
            val img = remember(bmp) { bmp.asImageBitmap() }
            Image(
                img, contentDescription = n.title ?: str(R.string.image),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp).clip(themeShape(10)).padding(bottom = 10.dp),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (n.countdown != null) CountdownRing(n.countdown) else {
                Box(Modifier.size(48.dp).clip(CircleShape).background(AppColors.accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                    Icon(NoticeIcons.of(n.icon), contentDescription = null, tint = AppColors.accent, modifier = Modifier.size(24.dp))
                }
            }
            Column(Modifier.padding(end = 6.dp)) {
                n.label?.let {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (n.countdown != null) Icon(NoticeIcons.of(n.icon), contentDescription = null, tint = AppColors.accent, modifier = Modifier.size(16.dp))
                        Text(it, style = MaterialTheme.typography.labelLarge, color = AppColors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                n.title?.let {
                    Text(it, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = AppColors.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (n.message.isNotEmpty()) {
                    Text(n.message, style = MaterialTheme.typography.bodyMedium, color = if (n.title != null) AppColors.textDim else AppColors.text,
                        maxLines = 4, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun CountdownRing(c: HaCountdown) {
    var left by remember(c) { mutableIntStateOf(c.remaining(SystemClock.elapsedRealtime())) }
    LaunchedEffect(c) {
        while (left > 0) {
            delay((c.endsAt - (left - 1) * 1000L - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            left = c.remaining(SystemClock.elapsedRealtime())
        }
    }
    val track = AppColors.logoTile
    val accent = AppColors.accent
    Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(3.dp)) {
            val stroke = Stroke(5.dp.toPx(), cap = StrokeCap.Round)
            drawArc(track, 0f, 360f, useCenter = false, style = stroke)
            if (left > 0) drawArc(accent, -90f, 360f * left / maxOf(RING_SECS, c.total), useCenter = false, style = stroke)
        }
        Text(formatCountdown(left), color = AppColors.text, fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"))
    }
}

internal fun formatCountdown(secs: Int): String =
    if (secs >= 3600) "%d:%02d:%02d".format(Locale.ROOT, secs / 3600, secs / 60 % 60, secs % 60)
    else "%d:%02d".format(Locale.ROOT, secs / 60, secs % 60)
