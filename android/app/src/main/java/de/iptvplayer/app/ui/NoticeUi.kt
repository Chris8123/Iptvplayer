package de.iptvplayer.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.ha.HaNotice
import de.iptvplayer.app.ha.HomeAssistant
import kotlinx.coroutines.delay

/**
 * Hinweis aus Home Assistant oben rechts über allem (auch über dem Player).
 * Nimmt keinen Fokus: Fernbedienung bedient weiter die App. Verschwindet von selbst.
 */
@Composable
fun NoticeOverlay(ha: HomeAssistant) {
    val current by ha.notice.collectAsStateWithLifecycle()
    // Letzten Hinweis für die Ausblend-Animation behalten.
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
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.width(if (n.image != null) 400.dp else 340.dp)
            .clip(shape)
            .background(AppColors.surfaceHigh.copy(alpha = 0.94f))
            .padding(16.dp),
    ) {
        n.image?.let { bmp ->
            val img = remember(bmp) { bmp.asImageBitmap() }
            Image(
                img, contentDescription = n.title ?: "Bild",
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp).clip(RoundedCornerShape(10.dp)).padding(bottom = 10.dp),
            )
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
