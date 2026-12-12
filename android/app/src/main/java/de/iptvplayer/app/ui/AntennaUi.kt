package de.iptvplayer.app.ui

import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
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
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import de.iptvplayer.core.AntennaHunt
import kotlin.random.Random

/**
 * Easter Egg „Antenne ausrichten“ (7× OK auf „Über IPTV Player“): ◀ ▶ drehen die
 * Antenne (halten = schneller), bis das Rauschen einem klaren Testbild weicht.
 * OK = nächster Sender, Zurück = Ende. Spiellogik im Rust-Kern (`antenna.rs`).
 */
@Composable
internal fun AntennaPage(onDone: () -> Unit) {
    val context = LocalContext.current
    // Reste des früheren Easter Eggs (Tondateien, Bestwert) aufräumen.
    LaunchedEffect(Unit) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            java.io.File(context.cacheDir, "game").deleteRecursively()
            context.deleteSharedPreferences("game")
        }
    }
    val game = remember { AntennaHunt(Random.nextLong().toULong()) }
    DisposableEffect(game) { onDispose { game.close() } }
    var view by remember { mutableStateOf(game.view()) }
    var frame by remember { mutableLongStateOf(0L) }
    val focus = remember { FocusRequester() }
    BackHandler(onBack = onDone)
    LaunchedEffect(Unit) {
        runCatching { focus.requestFocus() }
        var last = withFrameMillis { it }
        while (true) {
            val now = withFrameMillis { it }
            view = game.tick((now - last).coerceIn(0, 250).toUInt())
            frame = now
            last = now
        }
    }
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(focus).focusable()
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                val fast = ev.nativeKeyEvent.repeatCount > 3
                when (ev.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { view = game.turn(if (fast) -4f else -1f); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { view = game.turn(if (fast) 4f else 1f); true }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> { view = game.nextRound(); true }
                    else -> false
                }
            }
            .pointerInput(Unit) { detectHorizontalDragGestures { _, dx -> view = game.turn(dx / 8f) } }
            .pointerInput(Unit) { detectTapGestures { view = game.nextRound() } },
    ) {
        val v = view
        Canvas(Modifier.fillMaxSize()) {
            // Testbild in eigenem Design: Farbbalken, Kreis, Raster; Deckkraft = Signal.
            val a = v.signal.coerceIn(0f, 1f)
            val bars = listOf(0xFFE8E8E8, 0xFFE8D84A, 0xFF4AD8D8, 0xFF4AD84A, 0xFFD84AD8, 0xFFD84A4A, 0xFF4A4AD8)
            val bw = size.width / bars.size
            bars.forEachIndexed { i, c ->
                drawRect(Color(c).copy(alpha = a), Offset(i * bw, 0f), Size(bw + 1f, size.height * 0.7f))
            }
            for (i in 0..8) {
                val x = size.width * i / 8f
                drawLine(Color.White.copy(alpha = a * 0.25f), Offset(x, 0f), Offset(x, size.height * 0.7f), 2f)
            }
            val c = Offset(size.width / 2, size.height * 0.35f)
            drawCircle(Color.Black.copy(alpha = a * 0.6f), size.height * 0.22f, c)
            drawCircle(Color.White.copy(alpha = a), size.height * 0.22f, c, style = Stroke(4f))
            drawRect(Color(0xFF1B1B2E).copy(alpha = a), Offset(0f, size.height * 0.7f), Size(size.width, size.height * 0.3f))
            // Rauschen: je schwächer das Signal, desto mehr Punkte (Muster wechselt je Bild).
            val rnd = Random(frame)
            val dots = ((1f - a) * 1600).toInt()
            val dot = size.minDimension / 140f
            repeat(dots) {
                val g = rnd.nextFloat()
                drawRect(Color(g, g, g), Offset(rnd.nextFloat() * size.width, rnd.nextFloat() * size.height), Size(dot, dot))
            }
            // Antenne unten mittig, gedreht nach Richtung.
            val base = Offset(size.width / 2, size.height * 0.9f)
            rotate(v.angle, pivot = base) {
                drawLine(Color(0xFFB0BEC5), base, base.copy(y = base.y - size.height * 0.12f), 6f)
                drawLine(Color(0xFFB0BEC5), base.copy(x = base.x - 40f, y = base.y - size.height * 0.1f),
                    base.copy(x = base.x + 40f, y = base.y - size.height * 0.1f), 5f)
            }
            // Haltebalken.
            if (v.lock > 0f && !v.found) {
                drawRect(AppColors.accent, Offset(size.width * 0.3f, size.height * 0.97f), Size(size.width * 0.4f * v.lock, 6f))
            }
        }
        Column(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Antenne ausrichten · Sender ${v.round}", color = Color.White, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 12.dp, vertical = 4.dp))
        }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(bottom = 40.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (v.found) "${v.hint}\nDesign by C. Strunk" else v.hint,
                color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 12.dp, vertical = 6.dp),
            )
            Text("◀ ▶ drehen (halten = schneller) · Zurück = Ende", color = Color.White.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp))
        }
    }
}
