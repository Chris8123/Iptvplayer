package de.iptvplayer.app.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import de.iptvplayer.core.CatObstacle
import de.iptvplayer.core.CatPose
import de.iptvplayer.core.CatRun
import de.iptvplayer.core.CatView
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

private const val WORLD_W = 160f
private const val CAT_X = 22f
private val FUR = Color(0xFFE8913A)
private val FUR_DARK = Color(0xFFB8641E)
private val FUR_LIGHT = Color(0xFFF7D9AE)
private val SKY = Color(0xFF14141F)
private val GROUND = Color(0xFF2A2A3D)

@Composable
internal fun CatRunPage(onDone: () -> Unit) {
    val game = remember { CatRun(Random.nextLong().toULong()) }
    DisposableEffect(game) { onDispose { game.close() } }
    var view by remember { mutableStateOf(game.view()) }
    var clock by remember { mutableLongStateOf(0L) }
    val focus = remember { FocusRequester() }
    BackHandler(onBack = onDone)
    LaunchedEffect(Unit) {
        runCatching { focus.requestFocus() }
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            view = game.tick((now - last).coerceIn(0, 250).toUInt())
            clock = now
            last = now
        }
    }
    Box(
        Modifier.fillMaxSize().background(SKY)
            .focusRequester(focus).focusable()
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown || ev.nativeKeyEvent.repeatCount > 0) return@onKeyEvent false
                when (ev.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DPAD_UP,
                    KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_BUTTON_A -> { view = game.jump(); true }
                    else -> false
                }
            }
            .pointerInput(Unit) { detectTapGestures { view = game.jump() } },
    ) {
        val v = view
        Canvas(Modifier.fillMaxSize()) { drawWorld(v, clock) }
        Column(Modifier.align(Alignment.TopEnd).padding(24.dp), horizontalAlignment = Alignment.End) {
            Text(
                str(R.string.cat_score_best, v.score.toString(), v.best.toString()),
                color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge,
            )
        }
        Column(Modifier.align(Alignment.Center).fillMaxWidth().padding(bottom = 80.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (v.hint.isNotEmpty()) {
                Text(
                    v.hint, color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.headlineSmall,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 16.dp, vertical = 8.dp),
                )
            }
        }
        Text(
            str(R.string.jump_ok_tap_back_quit), color = Color.White.copy(alpha = 0.7f),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp),
        )
    }
}

private fun DrawScope.drawWorld(v: CatView, clock: Long) {
    val u = size.width / WORLD_W
    val groundY = size.height * 0.72f

    drawCircle(Color(0xFFF2EFD8), size.height * 0.06f, Offset(size.width * 0.82f, size.height * 0.2f))
    val cloudShift = (v.distance * 0.15f) % (WORLD_W + 40f)
    for (i in 0 until 3) {
        val cx = ((i * 70f - cloudShift) % (WORLD_W + 40f) + WORLD_W + 40f) % (WORLD_W + 40f) - 20f
        val cy = size.height * (0.16f + 0.1f * i)
        drawRoundRect(Color.White.copy(alpha = 0.10f), Offset(cx * u, cy), Size(26f * u, 5f * u), androidx.compose.ui.geometry.CornerRadius(2.5f * u))
        drawRoundRect(Color.White.copy(alpha = 0.10f), Offset((cx + 6f) * u, cy - 3f * u), Size(14f * u, 5f * u), androidx.compose.ui.geometry.CornerRadius(2.5f * u))
    }

    drawRect(GROUND, Offset(0f, groundY), Size(size.width, size.height - groundY))
    drawLine(Color.White.copy(alpha = 0.5f), Offset(0f, groundY), Offset(size.width, groundY), 2f)
    val tick = 24f
    val off = v.distance % tick
    var gx = -off
    var i = 0
    while (gx < WORLD_W + tick) {
        val w = if (i % 3 == 0) 7f else 3f
        drawLine(Color.White.copy(alpha = 0.25f), Offset(gx * u, groundY + (6f + (i % 4) * 4f) * u), Offset((gx + w) * u, groundY + (6f + (i % 4) * 4f) * u), 3f)
        gx += tick
        i++
    }

    translate(0f, groundY) {
        scale(u, -u, pivot = Offset.Zero) {
            v.obstacles.forEach { drawObstacle(it) }
            drawCat(v, clock)
        }
    }
}

private fun DrawScope.drawObstacle(o: CatObstacle) {
    when (o.kind.toInt()) {
        0 -> {
            drawRect(Color(0xFFB88A5A), Offset(o.x, 0f), Size(o.w, o.h))
            drawRect(Color(0xFF8E683E), Offset(o.x, 0f), Size(o.w, o.h), style = Stroke(0.7f))
            drawRect(Color(0xFFD9C08F), Offset(o.x + o.w * 0.42f, 0f), Size(o.w * 0.16f, o.h))
        }
        1 -> {
            val potH = o.h * 0.45f
            val p = Path().apply {
                moveTo(o.x, potH); lineTo(o.x + o.w, potH)
                lineTo(o.x + o.w * 0.82f, 0f); lineTo(o.x + o.w * 0.18f, 0f); close()
            }
            drawPath(p, Color(0xFFC0583A))
            val mid = o.x + o.w / 2
            val green = Color(0xFF4CAF50)
            drawLine(green, Offset(mid, potH), Offset(mid, o.h), 0.9f, StrokeCap.Round)
            drawLine(green, Offset(mid, potH + (o.h - potH) * 0.4f), Offset(mid - o.w * 0.45f, o.h - 1.5f), 0.9f, StrokeCap.Round)
            drawLine(green, Offset(mid, potH + (o.h - potH) * 0.6f), Offset(mid + o.w * 0.45f, o.h - 0.5f), 0.9f, StrokeCap.Round)
        }
        else -> {
            val colors = listOf(Color(0xFF4A78C2), Color(0xFFC25A5A), Color(0xFF5AAE7A))
            val n = 3
            val bh = o.h / n
            for (k in 0 until n) {
                val shift = if (k == 1) o.w * 0.08f else 0f
                drawRect(colors[k], Offset(o.x + shift, k * bh), Size(o.w - shift, bh))
                drawRect(Color.Black.copy(alpha = 0.25f), Offset(o.x + shift, k * bh), Size(o.w - shift, bh), style = Stroke(0.4f))
            }
        }
    }
}

private fun DrawScope.drawCat(v: CatView, clock: Long) {
    val dead = v.pose == CatPose.Dead
    val t = clock / 1000f
    translate(CAT_X, v.y) {
        val pivot = if (dead) Offset(6f, 4f) else Offset.Zero
        rotate(if (dead) 180f else 0f, pivot = pivot) {
            drawCatBody(v, t)
        }
    }
}

private fun DrawScope.drawCatBody(v: CatView, t: Float) {
    val air = v.pose == CatPose.Jump || v.pose == CatPose.Fall
    val running = v.pose == CatPose.Run
    val phase = v.stride * 2f * PI.toFloat()
    val bob = if (running) 0.35f * sin(phase * 2f) else 0f

    val tailPath = Path().apply {
        moveTo(2f, 5.2f + bob)
        val lift = when {
            air -> 3.5f
            running -> 2.6f + 0.6f * sin(phase)
            else -> 3.2f + 0.8f * sin(t * 2.2f)
        }
        val sway = if (running) 0.8f * sin(phase + 1f) else 1.1f * sin(t * 2.4f)
        cubicTo(-1.5f, 5.2f + bob, -2.5f + sway, 5.2f + lift, -0.8f + sway, 6.6f + lift)
    }
    drawPath(tailPath, FUR_DARK, style = Stroke(1.5f, cap = StrokeCap.Round))

    fun leg(hipX: Float, offset: Float, front: Boolean) {
        val swing: Float
        val lift: Float
        when {
            air -> {
                swing = if (front) 1.0f else -1.0f
                lift = 0.8f
            }
            running -> {
                val a = phase + offset
                swing = sin(a)
                lift = max(0f, cos(a)) * 1.4f
            }
            else -> {
                swing = 0f
                lift = 0f
            }
        }
        val hipY = 3.8f + bob
        val foot = Offset(hipX + swing * 2.4f, 0.4f + lift)
        val kneeBend = if (front) 0.5f else -0.5f
        val knee = Offset((hipX + foot.x) / 2f + kneeBend * 0.4f, (hipY + foot.y) / 2f + (if (air) 0f else 0.4f))
        val col = if (front) FUR else FUR_DARK
        drawLine(col, Offset(hipX, hipY), knee, 1.5f, StrokeCap.Round)
        drawLine(col, knee, foot, 1.3f, StrokeCap.Round)
        drawCircle(col, 0.85f, foot)
    }
    leg(3.2f, PI.toFloat(), false)
    leg(4.4f, 0f, false)
    leg(8.4f, 0.5f * PI.toFloat() + PI.toFloat(), true)
    leg(9.4f, 0.5f * PI.toFloat(), true)

    drawOval(FUR, Offset(1.4f, 3.7f + bob), Size(9.2f, 4.2f))
    drawOval(FUR_LIGHT, Offset(3.2f, 3.8f + bob), Size(5.4f, 1.8f))
    drawLine(FUR_DARK, Offset(4f, 7.4f + bob), Offset(4.4f, 6.2f + bob), 0.6f, StrokeCap.Round)
    drawLine(FUR_DARK, Offset(5.6f, 7.7f + bob), Offset(5.8f, 6.4f + bob), 0.6f, StrokeCap.Round)
    drawLine(FUR_DARK, Offset(7.2f, 7.5f + bob), Offset(7.2f, 6.4f + bob), 0.6f, StrokeCap.Round)

    val head = Offset(10.6f, 7.4f + bob + (if (air && v.pose == CatPose.Jump) 0.5f else 0f))
    val ear = Path().apply {
        moveTo(head.x - 2.1f, head.y + 1.2f); lineTo(head.x - 1.5f, head.y + 3.6f); lineTo(head.x - 0.2f, head.y + 2.1f); close()
        moveTo(head.x + 0.3f, head.y + 2.2f); lineTo(head.x + 1.5f, head.y + 3.6f); lineTo(head.x + 2.1f, head.y + 1.0f); close()
    }
    drawPath(ear, FUR)
    drawCircle(FUR, 2.5f, head)
    drawCircle(FUR_LIGHT, 1.2f, Offset(head.x + 1.2f, head.y - 0.9f))

    val dead = v.pose == CatPose.Dead
    val blink = !dead && (t % 3.2f) > 3.05f
    val eye = Offset(head.x + 0.9f, head.y + 0.5f)
    when {
        dead -> {
            drawLine(Color.Black, Offset(eye.x - 0.5f, eye.y - 0.5f), Offset(eye.x + 0.5f, eye.y + 0.5f), 0.35f)
            drawLine(Color.Black, Offset(eye.x - 0.5f, eye.y + 0.5f), Offset(eye.x + 0.5f, eye.y - 0.5f), 0.35f)
        }
        blink -> drawLine(Color.Black, Offset(eye.x - 0.5f, eye.y), Offset(eye.x + 0.5f, eye.y), 0.3f)
        else -> {
            drawCircle(Color.White, 0.75f, eye)
            drawCircle(Color.Black, 0.45f, Offset(eye.x + 0.2f, eye.y))
        }
    }
    drawCircle(Color(0xFFE57373), 0.35f, Offset(head.x + 2.4f, head.y - 0.3f))
    val wc = Color.White.copy(alpha = 0.8f)
    drawLine(wc, Offset(head.x + 2.0f, head.y - 0.5f), Offset(head.x + 4.4f, head.y + 0.2f), 0.2f)
    drawLine(wc, Offset(head.x + 2.0f, head.y - 0.8f), Offset(head.x + 4.4f, head.y - 1.2f), 0.2f)
}
