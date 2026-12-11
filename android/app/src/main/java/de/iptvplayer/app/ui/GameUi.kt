package de.iptvplayer.app.ui

import android.content.Context
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import de.iptvplayer.core.GameEvent
import de.iptvplayer.core.GameView
import de.iptvplayer.core.gameSound
import de.iptvplayer.core.ItemKind
import de.iptvplayer.core.StarGame
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Easter Egg „Sternenfänger“ (7× OK auf „Über IPTV Player“). ◀ ▶ bewegen den Korb,
 * OK startet neu, Zurück beendet. Auf dem Handy: linke/rechte Bildschirmhälfte gedrückt halten.
 * Die Spiellogik läuft im Rust-Kern (`game.rs`).
 */
@Composable
internal fun StarGamePage(onDone: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences("game", Context.MODE_PRIVATE) }
    val game = remember { StarGame(System.nanoTime().toULong()) }
    val sounds = remember { GameSounds() }
    DisposableEffect(game) { onDispose { game.close(); sounds.release() } }
    var view by remember { mutableStateOf(game.step(0u, 0)) }
    var dir by remember { mutableIntStateOf(0) }
    var best by remember { mutableIntStateOf(prefs.getInt("best", 0)) }
    val focus = remember { FocusRequester() }
    BackHandler(onBack = onDone)

    LaunchedEffect(game) {
        runCatching { focus.requestFocus() }
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            view = game.step((now - last).coerceIn(0, 100).toUInt(), dir.toByte())
            view.events.forEach(sounds::play)
            last = now
            if (view.score.toInt() > best) {
                best = view.score.toInt()
                prefs.edit { putInt("best", best) }
            }
        }
    }

    Box(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF05070F), Color(0xFF14213D))))
            .focusRequester(focus)
            .focusable()
            .onKeyEvent { ev ->
                val down = ev.type == KeyEventType.KeyDown
                when (ev.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { dir = if (down) -1 else if (dir == -1) 0 else dir; true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { dir = if (down) 1 else if (dir == 1) 0 else dir; true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                        if (down && view.over) view = game.restart().also { it.events.forEach(sounds::play) }
                        true
                    }
                    else -> false
                }
            }
            .pointerInput(game) {
                awaitEachGesture {
                    val start = awaitFirstDown()
                    if (view.over) {
                        view = game.restart().also { it.events.forEach(sounds::play) }
                    } else {
                        dir = if (start.position.x < size.width / 2) -1 else 1
                    }
                    do {
                        val ev = awaitPointerEvent()
                        ev.changes.firstOrNull()?.let { dir = if (it.position.x < size.width / 2) -1 else 1 }
                    } while (ev.changes.any { it.pressed })
                    dir = 0
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) { drawGame(view) }
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("★ ${view.score}", color = Color(0xFFFFE082), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Text("   Level ${view.level}", color = Color.White, style = MaterialTheme.typography.titleMedium)
            Text("   Rekord $best", color = AppColors.textDim, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Text("♥".repeat(view.lives.toInt()), color = Color(0xFFEF5350), style = MaterialTheme.typography.titleLarge)
        }
        if (view.over) {
            Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Sternenfänger", color = Color(0xFFFFE082), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                Text("${view.score} Sterne gefangen", color = Color.White, style = MaterialTheme.typography.titleMedium)
                Text("OK = nochmal · Zurück = Ende", color = AppColors.textDim, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 8.dp))
            }
        } else if (view.score == 0u && view.lives.toInt() == 3) {
            Text("◀ ▶ Korb bewegen · Sterne fangen, Meteoren ausweichen", color = AppColors.textDim,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp))
        }
    }
}

private fun DrawScope.drawGame(v: GameView) {
    val w = size.width
    val h = size.height
    val r = 0.025f * minOf(w, h) * 1.6f
    for (it in v.items) {
        val c = Offset(it.x * w, it.y * h)
        when (it.kind) {
            ItemKind.STAR -> drawStar(c, r, Color(0xFFFFF59D))
            ItemKind.GOLD -> drawStar(c, r * 1.35f, Color(0xFFFFB300))
            ItemKind.METEOR -> {
                drawLine(Color(0x66FF7043), c.copy(y = c.y - r * 3), c, strokeWidth = r * 0.9f)
                drawCircle(Color(0xFF8D6E63), r, c)
                drawCircle(Color(0xFF5D4037), r * 0.35f, c + Offset(r * 0.3f, -r * 0.2f))
            }
        }
    }
    val bw = v.basketW * w
    val bh = h * 0.035f
    drawRoundRect(
        Brush.horizontalGradient(listOf(Color(0xFF4FC3F7), Color(0xFF0288D1))),
        topLeft = Offset(v.basketX * w - bw / 2, v.basketY * h - bh / 2),
        size = Size(bw, bh),
        cornerRadius = CornerRadius(bh / 2, bh / 2),
    )
}

private fun DrawScope.drawStar(c: Offset, r: Float, color: Color) {
    val p = Path()
    for (i in 0 until 10) {
        val rr = if (i % 2 == 0) r else r * 0.45f
        val a = -PI / 2 + i * PI / 5
        val x = c.x + (rr * cos(a)).toFloat()
        val y = c.y + (rr * sin(a)).toFloat()
        if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
    }
    p.close()
    drawPath(p, color)
}

/**
 * Spielt die im Rust-Kern erzeugten Töne. Kanal „Spiel“ (USAGE_GAME): folgt der Medienlautstärke
 * der Fernbedienung. Fehler beim Audio (z. B. kein Ausgang) werden ignoriert – das Spiel läuft weiter.
 * Ein durchlaufender Stream-Track mit kleinem Mischer (max. 4 Stimmen). Vorher je Ton ein
 * MODE_STATIC-Track mit stop()/reloadStaticData(): auf manchen Geräten
 * (u. a. Fire OS) blieben Töne stumm, kamen verspätet oder schnitten sich gegenseitig ab.
 */
private class GameSounds {
    private val pcm: Map<GameEvent, ShortArray> =
        GameEvent.entries.associateWith { runCatching { gameSound(it).toShortArray() }.getOrDefault(ShortArray(0)) }
    private val queue = java.util.concurrent.ConcurrentLinkedQueue<ShortArray>()
    @Volatile private var running = true

    init { Thread({
        val track = runCatching {
            val min = AudioTrack.getMinBufferSize(22_050, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(22_050).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, CHUNK * 4))
                .build().also { it.play() }
        }.getOrNull() ?: return@Thread
        class Voice(val pcm: ShortArray, var pos: Int = 0)
        val voices = ArrayList<Voice>()
        val mix = IntArray(CHUNK)
        val out = ShortArray(CHUNK)
        try {
            while (running) {
                while (true) {
                    val s = queue.poll() ?: break
                    if (voices.size >= MAX_VOICES) voices.removeAt(0)
                    voices += Voice(s)
                }
                mix.fill(0)
                for (v in voices) {
                    val n = minOf(CHUNK, v.pcm.size - v.pos)
                    for (i in 0 until n) mix[i] += v.pcm[v.pos + i].toInt()
                    v.pos += n
                }
                voices.removeAll { it.pos >= it.pcm.size }
                for (i in 0 until CHUNK) out[i] = mix[i].coerceIn(-32768, 32767).toShort()
                // blockiert, bis Platz im Puffer ist: hält den Takt (~12 ms je Block)
                if (track.write(out, 0, CHUNK) < 0) break
            }
        } finally {
            runCatching { track.pause(); track.flush(); track.release() }
        }
    }, "game-sound").apply { isDaemon = true; start() } }

    fun play(e: GameEvent) {
        val s = pcm[e] ?: return
        if (s.isNotEmpty() && queue.size < MAX_VOICES) queue.add(s)
    }

    fun release() { running = false }

    private companion object {
        const val CHUNK = 256
        const val MAX_VOICES = 4
    }
}
