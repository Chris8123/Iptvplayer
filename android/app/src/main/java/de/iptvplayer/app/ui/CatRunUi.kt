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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.imageResource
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
import de.iptvplayer.core.CatSound
import de.iptvplayer.core.catSound
import de.iptvplayer.core.catSoundRate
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
    val motion = remember { CatMotion() }
    val extras = listOf(
        ImageBitmap.imageResource(R.drawable.game_extra),
        ImageBitmap.imageResource(R.drawable.game_extra2),
        ImageBitmap.imageResource(R.drawable.game_extra3),
    )
    val sounds = remember { CatSounds() }
    DisposableEffect(sounds) { onDispose { sounds.release() } }
    BackHandler(onBack = onDone)
    LaunchedEffect(Unit) {
        runCatching { focus.requestFocus() }
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            val dt = ((now - last).coerceIn(1, 250)) / 1000f
            val next = game.tick((now - last).coerceIn(0, 250).toUInt())
            val vy = (next.y - motion.lastY) / dt
            val target = (vy / 90f).coerceIn(-1f, 1f) * 14f
            val tailTarget = when (next.pose) { CatPose.JUMP, CatPose.FALL -> 3.6f; CatPose.RUN -> 2.4f; CatPose.DEAD -> 1.0f; else -> 3.0f }
            motion.tailVel += ((tailTarget - motion.tailLift) * 70f - motion.tailVel * 8f - vy * 0.12f) * dt
            motion.tailLift = (motion.tailLift + motion.tailVel * dt).coerceIn(0.4f, 5.2f)
            motion.pitch += (target - motion.pitch) * (dt * 14f).coerceAtMost(1f)
            motion.squash += (0f - motion.squash) * (dt * 12f).coerceAtMost(1f)
            if (next.pose != motion.lastPose) {
                when (next.pose) {
                    CatPose.JUMP -> { motion.squash = -0.14f; sounds.play(CatSound.JUMP) }
                    CatPose.RUN -> if (motion.lastPose == CatPose.FALL || motion.lastPose == CatPose.JUMP) { motion.squash = 0.18f; sounds.play(CatSound.LAND) }
                    CatPose.DEAD -> sounds.play(CatSound.HIT)
                    else -> {}
                }
                motion.lastPose = next.pose
            }
            motion.lastY = next.y
            view = next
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
        Canvas(Modifier.fillMaxSize()) { drawWorld(v, clock, motion, extras) }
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

private fun DrawScope.drawWorld(v: CatView, clock: Long, motion: CatMotion, extras: List<ImageBitmap>) {
    val extra = extras[(v.peekKind.toInt()).coerceIn(0, extras.size - 1)]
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

    if (v.peek > 0f) {
        val hillW = 36f * u
        val hillH = 9f * u
        val cx = (128f - v.peekProgress * 74f) * u
        val headW = 15f * u
        val headH = headW * extra.height / extra.width
        val wobble = sin(v.peekProgress * 14f) * 0.6f * u
        val top = groundY - v.peek * (hillH + headH * 0.5f)
        clipRect(0f, 0f, size.width, groundY) {
            drawImage(
                extra, srcOffset = androidx.compose.ui.unit.IntOffset.Zero,
                srcSize = androidx.compose.ui.unit.IntSize(extra.width, extra.height),
                dstOffset = androidx.compose.ui.unit.IntOffset((cx - headW / 2 + wobble).toInt(), top.toInt()),
                dstSize = androidx.compose.ui.unit.IntSize(headW.toInt(), headH.toInt()),
                filterQuality = androidx.compose.ui.graphics.FilterQuality.Medium,
            )
        }
        val hill = Path().apply {
            moveTo(cx - hillW / 2, groundY)
            cubicTo(cx - hillW * 0.32f, groundY - hillH * 1.25f, cx + hillW * 0.32f, groundY - hillH * 1.25f, cx + hillW / 2, groundY)
            close()
        }
        drawPath(hill, Color(0xFF1F3B2C))
        drawLine(Color.White.copy(alpha = 0.5f), Offset(0f, groundY), Offset(size.width, groundY), 2f)
    }

    translate(0f, groundY) {
        scale(u, -u, pivot = Offset.Zero) {
            v.obstacles.forEach { drawObstacle(it) }
            drawCat(v, clock, motion)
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

private class CatMotion {
    var pitch = 0f
    var squash = 0f
    var lastY = 0f
    var lastPose = CatPose.IDLE
    var tailLift = 2.6f
    var tailVel = 0f
}

private fun DrawScope.drawCat(v: CatView, clock: Long, m: CatMotion) {
    val dead = v.pose == CatPose.DEAD
    val t = clock / 1000f
    translate(CAT_X, v.y) {
        val sq = m.squash
        scale(1f + sq * 0.5f, 1f - sq, pivot = Offset(6f, 0f)) {
            if (dead) {
                rotate(180f, pivot = Offset(6f, 4f)) { drawCatBody(v, t, m) }
            } else {
                rotate(m.pitch, pivot = Offset(6f, 4f)) { drawCatBody(v, t, m) }
            }
        }
    }
}

private fun smooth(x: Float) = x * x * (3f - 2f * x)

private fun DrawScope.limb(hip: Offset, foot: Offset, l1: Float, l2: Float, bendForward: Boolean, color: Color, width: Float) {
    val dx = foot.x - hip.x
    val dy = foot.y - hip.y
    val d = kotlin.math.sqrt(dx * dx + dy * dy).coerceIn(0.01f, l1 + l2 - 0.02f)
    val a = (l1 * l1 - l2 * l2 + d * d) / (2f * d)
    val h = kotlin.math.sqrt(max(0f, l1 * l1 - a * a))
    val ux = dx / d
    val uy = dy / d
    val side = if (bendForward) 1f else -1f
    val knee = Offset(hip.x + ux * a - uy * h * side, hip.y + uy * a + ux * h * side)
    drawLine(color, hip, knee, width, StrokeCap.Round)
    drawLine(color, knee, foot, width * 0.85f, StrokeCap.Round)
    drawCircle(color, width * 0.62f, Offset(foot.x + 0.35f, foot.y + 0.1f))
}

private fun DrawScope.drawCatBody(v: CatView, t: Float, m: CatMotion) {
    val air = v.pose == CatPose.JUMP || v.pose == CatPose.FALL
    val running = v.pose == CatPose.RUN
    val dead = v.pose == CatPose.DEAD
    val cycle = v.stride
    val p2 = 2f * PI.toFloat()
    val c = cycle * p2
    val arch = if (running) 0.55f else 0f
    val shoulderLift = arch * sin(c + 0.3f)
    val hipLift = -arch * sin(c + 0.3f) * 0.8f
    val bob = if (running) 0.22f * (1f - kotlin.math.abs(sin(c + 0.4f))) - 0.08f else 0f
    val breathe = if (!running && !air) 0.08f * sin(t * 2.6f) else 0f
    val bodyY = 4.6f + bob + breathe
    val hipY = bodyY + hipLift
    val shY = bodyY + shoulderLift
    val headLag = if (running) -0.4f * shoulderLift + 0.25f * sin(c + 1.5f) else 0f

    val tailBase = Offset(1.9f, hipY + 0.7f)
    val tailPath = Path().apply {
        moveTo(tailBase.x, tailBase.y)
        val rise = m.tailLift + (if (running) 0.35f * sin(c - 0.8f) else 0.5f * sin(t * 1.8f))
        val wag = if (running) 0.9f * sin(c - 1.6f) else 1.2f * sin(t * 2.1f)
        val mid = Offset(tailBase.x - 2.2f, tailBase.y + rise * 0.2f)
        val tip = Offset(tailBase.x - 2.6f + wag * 0.5f, tailBase.y + rise)
        cubicTo(tailBase.x - 1f, tailBase.y - 0.2f, mid.x - 0.6f + wag * 0.3f, mid.y, tip.x, tip.y)
    }
    drawPath(tailPath, FUR_DARK, style = Stroke(1.5f, cap = StrokeCap.Round))

    fun leg(hipX: Float, phaseOffset: Float, front: Boolean) {
        val hip = Offset(hipX, (if (front) shY else hipY) - 0.5f)
        val color = if (front) FUR else FUR_DARK
        val foot: Offset = when {
            air -> {
                val ext = if (v.pose == CatPose.JUMP) 1f else 0.4f
                if (front) Offset(hipX + 2.6f * ext + 0.4f, hip.y - 2.3f + (1f - ext) * 0.3f)
                else Offset(hipX - 2.7f * ext - 0.2f, hip.y - 2.2f + (1f - ext) * 0.3f)
            }
            running -> {
                val ph = ((cycle + phaseOffset) % 1f + 1f) % 1f
                val reach = 2.3f
                val stance = 0.5f
                if (ph < stance) {
                    val k = ph / stance
                    Offset(hipX + reach * (1f - 2f * k), 0.35f)
                } else {
                    val k = (ph - stance) / (1f - stance)
                    Offset(hipX - reach + 2f * reach * smooth(k), 0.35f + 2.1f * sin(k * PI.toFloat()))
                }
            }
            dead -> Offset(hipX + (if (front) 1.8f else -1.8f), hip.y - 2.6f)
            else -> Offset(hipX + 0.2f, 0.35f)
        }
        limb(hip, foot, 2.0f, 2.1f, bendForward = !front, color = color, width = 1.45f)
    }
    leg(2.9f, 0.5f, false)
    leg(4.1f, 0.58f, false)
    leg(8.1f, 0.0f, true)
    leg(9.3f, 0.08f, true)

    val rx = 1.8f
    val fx = 9.6f
    val gather = if (running) 0.35f * cos(c + 0.3f) else 0f
    val body = Path().apply {
        moveTo(rx, hipY - 0.2f)
        cubicTo(rx, hipY + 2.2f, rx + 3.6f, hipY + 2.5f + gather, fx - 0.2f, shY + 1.9f)
        cubicTo(fx + 1.4f, shY + 1.3f, fx + 1.4f, shY - 0.9f, fx, shY - 1.1f)
        cubicTo(fx - 3.6f, shY - 1.7f - gather, rx + 1.2f, hipY - 1.8f, rx, hipY - 0.2f)
        close()
    }
    drawPath(body, FUR)
    val belly = Path().apply {
        moveTo(3.4f, hipY - 1.3f)
        cubicTo(5f, hipY - 1.8f, 8f, shY - 1.4f, 9.2f, shY - 0.9f)
        cubicTo(8f, shY - 0.4f, 5f, hipY - 0.6f, 3.4f, hipY - 1.3f)
        close()
    }
    drawPath(belly, FUR_LIGHT)
    for ((k, dy) in listOf(0.28f to 2.0f, 0.5f to 2.3f, 0.72f to 2.2f)) {
        val sx = rx + (fx - rx) * k
        val sy = hipY + (shY - hipY) * k
        drawLine(FUR_DARK, Offset(sx, sy + dy), Offset(sx + 0.3f, sy + dy - 1.2f), 0.55f, StrokeCap.Round)
    }

    val jumpLift = if (v.pose == CatPose.JUMP) 0.5f else if (v.pose == CatPose.FALL) -0.2f else 0f
    val head = Offset(10.9f, shY + 2.3f + headLag + jumpLift)
    val earFlick = if (!running && !air && !dead && (t % 4.1f) > 3.9f) 0.35f else 0f
    val ear = Path().apply {
        moveTo(head.x - 2.0f, head.y + 1.3f); lineTo(head.x - 1.6f + earFlick, head.y + 3.7f); lineTo(head.x - 0.2f, head.y + 2.2f); close()
        moveTo(head.x + 0.3f, head.y + 2.3f); lineTo(head.x + 1.4f + earFlick, head.y + 3.7f); lineTo(head.x + 2.0f, head.y + 1.1f); close()
    }
    drawPath(ear, FUR)
    drawCircle(FUR, 2.5f, head)
    drawCircle(FUR_LIGHT, 1.2f, Offset(head.x + 1.2f, head.y - 0.9f))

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
            val look = if (air) 0.25f else 0.2f
            drawCircle(Color.Black, 0.45f, Offset(eye.x + look, eye.y + (if (v.pose == CatPose.FALL) -0.1f else 0f)))
        }
    }
    drawCircle(Color(0xFFE57373), 0.35f, Offset(head.x + 2.4f, head.y - 0.3f))
    val wc = Color.White.copy(alpha = 0.8f)
    val flutter = if (running || air) 0.25f * sin(t * 40f) else 0f
    drawLine(wc, Offset(head.x + 2.0f, head.y - 0.5f), Offset(head.x + 4.4f, head.y + 0.2f + flutter), 0.2f)
    drawLine(wc, Offset(head.x + 2.0f, head.y - 0.8f), Offset(head.x + 4.4f, head.y - 1.2f - flutter), 0.2f)
}

private class CatSounds {
    private val tracks = HashMap<CatSound, android.media.AudioTrack?>()

    private fun build(kind: CatSound): android.media.AudioTrack? = runCatching {
        val pcm = catSound(kind).toShortArray()
        val track = android.media.AudioTrack.Builder()
            .setAudioAttributes(
                android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_GAME)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                android.media.AudioFormat.Builder()
                    .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(catSoundRate().toInt())
                    .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(pcm.size * 2)
            .setTransferMode(android.media.AudioTrack.MODE_STATIC)
            .build()
        track.write(pcm, 0, pcm.size)
        track
    }.getOrNull()

    fun play(kind: CatSound) {
        runCatching {
            val track = tracks.getOrPut(kind) { build(kind) } ?: return
            track.stop()
            track.reloadStaticData()
            track.play()
        }
    }

    fun release() {
        tracks.values.forEach { runCatching { it?.release() } }
        tracks.clear()
    }
}
