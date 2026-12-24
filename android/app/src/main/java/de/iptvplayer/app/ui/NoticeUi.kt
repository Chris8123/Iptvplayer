package de.iptvplayer.app.ui

import android.os.SystemClock
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.Lang
import de.iptvplayer.app.R
import de.iptvplayer.app.ha.HaCountdown
import de.iptvplayer.app.ha.HaNotice
import de.iptvplayer.app.ha.HomeAssistant
import de.iptvplayer.app.ha.NoticePlace
import de.iptvplayer.app.isTv
import de.iptvplayer.app.player.Overlay
import de.iptvplayer.app.player.PlayerUi
import de.iptvplayer.app.player.PlayerViewModel
import de.iptvplayer.app.str
import de.iptvplayer.core.HaGauge
import kotlinx.coroutines.delay
import java.text.NumberFormat
import java.util.Locale

private const val RING_SECS = 120
private const val GAUGE_START = 135f
private const val GAUGE_SWEEP = 270f

private object NoticeColors {
    val card = Color(0xD90E0E10)
    val text = Color.White
    val dim = Color(0xFFC4C4CA)
    val track = Color(0xFF4A4A50)
    val warning = Color(0xFFFFB454)
    val accent: Color get() = if (AppColors.variant.dark) AppColors.accent else Color(0xFF6EA8FF)
}

@Composable
fun NoticeOverlay(ha: HomeAssistant, player: PlayerViewModel) {
    val notices by ha.notices.collectAsStateWithLifecycle()
    if (notices.isEmpty()) return
    val style by ha.style.collectAsStateWithLifecycle()
    val ui by player.ui.collectAsStateWithLifecycle()
    val bottom = style.place == NoticePlace.BOTTOM_RIGHT
    val side = if (style.place == NoticePlace.TOP_LEFT) Alignment.Start else Alignment.End
    val corner = when (style.place) {
        NoticePlace.TOP_RIGHT -> Alignment.TopEnd
        NoticePlace.TOP_LEFT -> Alignment.TopStart
        NoticePlace.BOTTOM_RIGHT -> Alignment.BottomEnd
    }
    val density = LocalDensity.current
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(clearance(style.place, ui)), contentAlignment = corner) {
        CompositionLocalProvider(LocalDensity provides Density(density.density * style.size.scale, density.fontScale)) {
            LazyColumn(userScrollEnabled = false, horizontalAlignment = side, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(if (bottom) notices.asReversed() else notices, key = { it.key }) { n -> NoticeCard(n, Modifier.animateItem()) { ha.tapped(n) } }
            }
        }
    }
}

private fun clearance(place: NoticePlace, ui: PlayerUi): PaddingValues {
    val taken = when (place) {
        NoticePlace.TOP_RIGHT -> ui.digits.isNotEmpty() || ui.nextUpSecs != null
        NoticePlace.TOP_LEFT -> ui.timeshift != null || ui.paused || ui.showStats
        NoticePlace.BOTTOM_RIGHT -> ui.active && ui.overlay != Overlay.NONE
    }
    val gap = if (!taken) 24.dp else if (place == NoticePlace.BOTTOM_RIGHT) 240.dp else if (ui.showStats && place == NoticePlace.TOP_LEFT) 260.dp else 136.dp
    return if (place == NoticePlace.BOTTOM_RIGHT) PaddingValues(24.dp, 24.dp, 24.dp, gap) else PaddingValues(24.dp, gap, 24.dp, 24.dp)
}

@Composable
private fun NoticeCard(n: HaNotice, modifier: Modifier, onTap: () -> Unit) {
    val tap by rememberUpdatedState(onTap)
    val accent = if (n.spec.warning) NoticeColors.warning else NoticeColors.accent
    Column(
        modifier.then(if (n.image != null && !n.compact) Modifier.width(320.dp) else Modifier.widthIn(max = 360.dp))
            .clip(RoundedCornerShape(12.dp))
            .background(NoticeColors.card)
            .pointerInput(Unit) { detectTapGestures { tap() } }
            .animateContentSize(),
    ) {
        if (n.compact) {
            CompactRow(n, accent)
        } else {
            n.image?.let { bmp ->
                Box {
                    Image(remember(bmp) { bmp.asImageBitmap() }, contentDescription = n.spec.title ?: str(R.string.image), contentScale = ContentScale.FillWidth,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 240.dp))
                    if (n.replay) {
                        Text(str(R.string.notice_replay), color = NoticeColors.text, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.padding(8.dp).background(NoticeColors.card, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 3.dp))
                    }
                }
            }
            NoticeBody(n, accent)
            if (n.image != null) TimeBar(n, accent)
        }
    }
}

@Composable
private fun CompactRow(n: HaNotice, accent: Color) {
    Row(Modifier.padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(NoticeIcons.of(n.spec.icon), contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
        (n.spec.label ?: n.spec.title)?.let { Text(it, color = NoticeColors.dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false)) }
        n.countdown?.let { Text(formatCountdown(rememberRemaining(it)), color = NoticeColors.text, style = DIGITS, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) }
    }
}

@Composable
private fun NoticeBody(n: HaNotice, accent: Color) {
    val spec = n.spec
    val left = n.countdown?.let { rememberRemaining(it) }
    val gauge = spec.gauge
    val big = left?.let(::formatCountdown) ?: gauge?.let { formatValue(it.value, it.unit) }
    val headline = big ?: spec.title ?: spec.message
    val above = if (big == null) spec.label else listOfNotNull(spec.label, spec.title).joinToString(" · ").ifEmpty { null }
    val below = listOfNotNull(gauge?.current?.let { str(R.string.notice_current, formatValue(it, gauge.unit)) }, spec.message.takeIf { it.isNotEmpty() && it != headline })
    Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (n.image == null) NoticeRing(n, left, gauge, accent)
        Column {
            above?.let { Text(it, color = if (big == null) accent else NoticeColors.dim, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Text(headline, color = NoticeColors.text, style = DIGITS, fontSize = if (big != null) 24.sp else 17.sp, fontWeight = FontWeight.SemiBold,
                maxLines = if (spec.title == null && big == null) 4 else 1, overflow = TextOverflow.Ellipsis)
            below.forEach { Text(it, color = NoticeColors.dim, fontSize = 13.sp, maxLines = 4, overflow = TextOverflow.Ellipsis) }
            spec.action?.let {
                Text((if (LocalContext.current.isTv()) "☰  " else "") + it.label, color = accent, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun NoticeRing(n: HaNotice, left: Int?, gauge: HaGauge?, accent: Color) {
    val target = when {
        left != null -> left.toFloat() / maxOf(RING_SECS, n.countdown?.total ?: 1)
        gauge != null -> gaugeFraction(gauge)
        else -> 0f
    }
    val fraction by animateFloatAsState(target, label = "noticeRing")
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        if (left != null || gauge != null) {
            val start = if (gauge != null && left == null) GAUGE_START else -90f
            val sweep = if (gauge != null && left == null) GAUGE_SWEEP else 360f
            Canvas(Modifier.fillMaxSize().padding(2.dp)) {
                val stroke = Stroke(4.dp.toPx(), cap = StrokeCap.Round)
                drawArc(NoticeColors.track, start, sweep, useCenter = false, style = stroke)
                if (fraction > 0f) drawArc(accent, start, sweep * fraction, useCenter = false, style = stroke)
            }
        }
        Icon(NoticeIcons.of(n.spec.icon), contentDescription = null, tint = accent, modifier = Modifier.size(if (left == null && gauge == null) 28.dp else 20.dp))
    }
}

@Composable
private fun TimeBar(n: HaNotice, accent: Color) {
    val total = n.spec.seconds.toInt().coerceAtLeast(1) * 1000
    val part = remember(n.cardUntil) { Animatable(((n.cardUntil - SystemClock.elapsedRealtime()).toFloat() / total).coerceIn(0f, 1f)) }
    LaunchedEffect(n.cardUntil) { part.animateTo(0f, tween((part.value * total).toInt(), easing = LinearEasing)) }
    Canvas(Modifier.fillMaxWidth().height(3.dp)) {
        drawRect(NoticeColors.track)
        drawRect(accent, size = size.copy(width = size.width * part.value))
    }
}

@Composable
private fun rememberRemaining(c: HaCountdown): Int {
    var left by remember(c) { mutableIntStateOf(c.remaining(SystemClock.elapsedRealtime())) }
    LaunchedEffect(c) {
        while (left > 0) {
            delay((c.endsAt - (left - 1) * 1000L - SystemClock.elapsedRealtime()).coerceAtLeast(1L))
            left = c.remaining(SystemClock.elapsedRealtime())
        }
    }
    return left
}

private val DIGITS: TextStyle get() = TextStyle(fontFeatureSettings = "tnum")

internal fun gaugeFraction(g: HaGauge): Float = ((g.value - g.min) / (g.max - g.min)).coerceIn(0.0, 1.0).toFloat()

internal fun formatValue(value: Double, unit: String, locale: Locale = Lang.locale()): String {
    val number = NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 1 }.format(value)
    return if (unit.isEmpty()) number else "$number\u00a0$unit"
}

internal fun formatCountdown(secs: Int): String =
    if (secs >= 3600) "%d:%02d:%02d".format(Locale.ROOT, secs / 3600, secs / 60 % 60, secs % 60)
    else "%d:%02d".format(Locale.ROOT, secs / 60, secs % 60)
