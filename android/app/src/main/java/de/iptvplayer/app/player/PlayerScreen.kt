package de.iptvplayer.app.player

import androidx.compose.runtime.mutableLongStateOf
import kotlin.math.roundToInt
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.LazyRow
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.OptIn
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import de.iptvplayer.app.ui.ChannelLogo
import de.iptvplayer.app.ui.GuideScreen
import de.iptvplayer.app.ui.NowLine
import de.iptvplayer.app.ui.ProgrammeProgress
import de.iptvplayer.app.ui.hhmm
import de.iptvplayer.app.ui.rememberNow
import de.iptvplayer.app.ui.rememberWrapFocus
import de.iptvplayer.core.NowNext
import de.iptvplayer.core.displayName
import de.iptvplayer.core.vodDisplayName
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val Scrim = Color(0xD00E0E10)
private val Accent: Color get() = de.iptvplayer.app.ui.AppColors.accent

@OptIn(UnstableApi::class)
@Composable
fun PlayerScreen(vm: PlayerViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val engine by vm.engine.collectAsStateWithLifecycle()
    val tracks by vm.tracks.collectAsStateWithLifecycle()
    val nowNext by vm.nowNext.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { while (true) { vm.refreshNowNext(); delay(60_000) } }
    val isTv = (LocalConfiguration.current.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    val rootFocus = remember { FocusRequester() }

    FullscreenEffect(isTv)
    LifecycleEffect(vm)

    BackHandler {
        if (ui.nextUpSecs != null && ui.overlay in BAR_OVERLAYS) { vm.dismissNextUp(); return@BackHandler }
        when (ui.overlay) {
            Overlay.NONE -> vm.close()
            Overlay.AUDIO, Overlay.SUBTITLES -> vm.showOverlay(Overlay.MENU)
            Overlay.GUIDE -> vm.hideOverlay()
            else -> vm.hideOverlay()
        }
    }

    // Info-Leiste und Meldungen blenden sich selbst aus (Film: nicht, solange pausiert).
    val playing by produceIsPlaying(engine)
    LaunchedEffect(ui.overlay, ui.index, ui.groupIndex, playing) {
        when (ui.overlay) {
            Overlay.INFO -> if (ui.vod == null || playing) { delay(if (isTv) 4_000 else 3_000); vm.hideOverlay() }
            Overlay.INFO_FULL -> { delay(10_000); vm.hideOverlay() }
            else -> Unit
        }
    }
    LaunchedEffect(ui.message) { if (ui.message != null) { delay(3_000); vm.clearMessage() } }
    // Senderliste, Kacheln und Menüs schließen sich nach einer Weile ohne Tastendruck.
    var lastInput by remember { mutableLongStateOf(0L) }
    LaunchedEffect(ui.overlay, lastInput) {
        val timeout = OVERLAY_TIMEOUT_MS[ui.overlay] ?: return@LaunchedEffect
        delay(timeout)
        vm.hideOverlay()
    }
    // Ohne offenes Menü bekommt die Wiedergabefläche die Tasten.
    LaunchedEffect(ui.overlay) {
        if (ui.overlay in BAR_OVERLAYS) {
            withFrameNanos { }
            runCatching { rootFocus.requestFocus() }
        }
    }

    val current by rememberUpdatedState(ui)
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { lastInput = System.currentTimeMillis(); false }
            // onKeyEvent muss VOR focusable stehen, sonst kommen die Tasten nicht an.
            // Ist ein Menü/die Senderliste offen, gehen Tasten dorthin (nicht zappen).
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                if (current.overlay !in BAR_OVERLAYS) return@onKeyEvent false
                if (current.vod != null) handleVodKey(ev.nativeKeyEvent.keyCode, ev.nativeKeyEvent.repeatCount, current, vm)
                else handleKey(ev.nativeKeyEvent.keyCode, ev.nativeKeyEvent.repeatCount, current, vm)
            }
            .focusRequester(rootFocus)
            .focusable()
            .pointerInput(Unit) {
                detectTapGestures {
                    if (current.overlay == Overlay.NONE) vm.showOverlay(Overlay.INFO) else vm.hideOverlay()
                }
            },
    ) {
        val resize = when (ui.settings.aspectMode.toInt()) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    keepScreenOn = true
                    isFocusable = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    // Beim Neuverbinden/Umschalten letztes Bild stehen lassen statt 1–2 s Schwarz.
                    setKeepContentOnPlayerReset(true)
                }
            },
            update = { v ->
                if (v.player !== engine?.player) v.player = engine?.player
                v.resizeMode = resize
            },
            onRelease = { it.player = null },
            modifier = Modifier.fillMaxSize(),
        )

        StatusOverlay(ui.engine, Modifier.align(Alignment.Center))
        if (ui.showStats) engine?.let { StatsPanel(it, Modifier.align(Alignment.TopStart).padding(24.dp)) }
        if (ui.digits.isNotEmpty()) {
            Text(
                ui.digits, color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(32.dp).background(Scrim, RoundedCornerShape(12.dp)).padding(16.dp),
            )
        }
        ui.message?.let {
            Text(it, color = Color.White, modifier = Modifier.align(Alignment.TopCenter).padding(24.dp)
                .background(Scrim, RoundedCornerShape(8.dp)).padding(12.dp))
        }
        ui.timeshift?.let { ts ->
            val text = if (ts.waiting || ui.paused) {
                "⏸ Pause · Timeshift puffert ${clock(ts.bufferedSecs * 1000L)}" + if (isTv) " · OK = weiter" else ""
            } else {
                "⏱ ${clock(ts.behindSecs * 1000L)} hinter Live" + if (isTv) " · ◀ ▶ spulen · OK Pause · ☰ Zurück zu Live" else ""
            }
            Text(text, color = Color.White, fontSize = 14.sp,
                modifier = Modifier.align(Alignment.TopStart).padding(24.dp).background(Scrim, RoundedCornerShape(8.dp))
                    .clickable { vm.pauseLive() }.padding(horizontal = 12.dp, vertical = 8.dp))
        }
        val next = ui.vod?.nextEpisode
        if (ui.nextUpSecs != null && next != null) {
            Column(
                Modifier.align(Alignment.TopEnd).padding(32.dp).background(Scrim, RoundedCornerShape(12.dp))
                    .clickable { vm.nextEpisode() }.padding(16.dp),
            ) {
                Text("Nächste Folge in ${ui.nextUpSecs} s", color = Accent, fontWeight = FontWeight.SemiBold)
                Text("S${next.season} E${next.number} · ${next.title}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (isTv) "OK = jetzt · Zurück = ausblenden" else "Tippen = jetzt", color = Color.LightGray, fontSize = 12.sp)
            }
        }

        when (ui.overlay) {
            Overlay.INFO, Overlay.INFO_FULL, Overlay.BANNER -> if (ui.vod != null) VodBar(ui, engine, isTv, vm, Modifier.align(Alignment.BottomCenter))
                else InfoBar(ui, engine, isTv, vm, nowNext, full = ui.overlay != Overlay.INFO, Modifier.align(Alignment.BottomCenter))
            Overlay.LIST -> ChannelListOverlay(ui, vm, nowNext, Modifier.align(Alignment.CenterStart))
            Overlay.GUIDE -> GuideScreen(
                title = ui.group?.title.orEmpty(),
                channels = ui.channels,
                firstNumber = ui.group?.firstNumber,
                startIndex = ui.index,
                load = vm::programmes,
                onPlay = { vm.playFromGuide(it) },
                onClose = vm::hideOverlay,
                modifier = Modifier.background(Color(0xE60D1117)),
                loadArchive = vm::archiveDays,
                onCatchup = { c, p -> vm.startCatchup(c, p) },
            )
            Overlay.MENU -> MenuOverlay(ui, tracks, vm, Modifier.align(Alignment.CenterEnd))
            Overlay.AUDIO -> TrackOverlay(C.TRACK_TYPE_AUDIO, tracks, vm, Modifier.align(Alignment.CenterEnd))
            Overlay.SUBTITLES -> TrackOverlay(C.TRACK_TYPE_TEXT, tracks, vm, Modifier.align(Alignment.CenterEnd))
            Overlay.NONE -> Unit
        }
    }
}

/** Tastenbelegung der Fernbedienung, wenn kein Menü offen ist. */
private fun handleKey(code: Int, repeat: Int, ui: PlayerUi, vm: PlayerViewModel): Boolean {
    // Timeshift: ◀ ▶ spulen im Puffer, OK = Pause/Weiter (Zappen beendet Timeshift).
    if (ui.timeshift != null) {
        val step = if (repeat > 5) 30_000L else 10_000L
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { if (!ui.timeshift.waiting) vm.seekBy(-step); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (!ui.timeshift.waiting) vm.seekBy(step); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> { vm.pauseLive(); return true }
        }
    }
    when (code) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> vm.zap(+1)
        // ▼ in der großen Info-Leiste (nach OK): in die Kacheln EPG/Verlauf/letzte Sender.
        KeyEvent.KEYCODE_DPAD_DOWN -> if (ui.overlay == Overlay.INFO_FULL) vm.showOverlay(Overlay.BANNER) else vm.zap(-1)
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> vm.zap(-1)
        // OK: kompakte Info-Leiste → zweites OK: mit Beschreibung → drittes OK: Senderliste.
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> when {
            ui.digits.isNotEmpty() -> vm.commitDigits()
            ui.engine.status == EngineStatus.FAILED -> vm.retry()
            ui.overlay == Overlay.INFO -> vm.showOverlay(Overlay.INFO_FULL)
            ui.overlay == Overlay.INFO_FULL -> vm.showOverlay(Overlay.LIST)
            else -> vm.showOverlay(Overlay.INFO)
        }
        // ◀ öffnet die Senderliste am linken Rand (wie TiviMate).
        KeyEvent.KEYCODE_DPAD_LEFT -> vm.showOverlay(Overlay.LIST)
        // ▶ springt zum letzten Sender (◀ ist jetzt die Senderliste).
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_LAST_CHANNEL -> vm.lastChannel()
        KeyEvent.KEYCODE_INFO -> vm.showOverlay(if (ui.overlay == Overlay.INFO) Overlay.INFO_FULL else Overlay.INFO)
        KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV_DATA_SERVICE -> vm.showOverlay(Overlay.GUIDE)
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_TV_INPUT -> vm.showOverlay(Overlay.MENU)
        KeyEvent.KEYCODE_CAPTIONS -> vm.showOverlay(Overlay.SUBTITLES)
        KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> vm.showOverlay(Overlay.AUDIO)
        // Pause im Live-TV startet Timeshift (Aufnahme auf dem Gerät, danach zeitversetzt weiter).
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE -> vm.pauseLive()
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> vm.digit(code - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> vm.digit(code - KeyEvent.KEYCODE_NUMPAD_0)
        else -> return false
    }
    return true
}

/**
 * Langes OK auf der Fernbedienung (Taste gehalten): löst `action` einmal aus und
 * schluckt das anschließende Loslassen, damit nicht zusätzlich „OK“ ausgelöst wird.
 */
@Composable
fun Modifier.longOkKey(action: () -> Unit): Modifier {
    var fired by remember { mutableStateOf(false) }
    return onPreviewKeyEvent { ev ->
        val code = ev.nativeKeyEvent.keyCode
        if (code != KeyEvent.KEYCODE_DPAD_CENTER && code != KeyEvent.KEYCODE_ENTER) return@onPreviewKeyEvent false
        when {
            ev.type == KeyEventType.KeyDown && ev.nativeKeyEvent.repeatCount > 0 -> {
                if (!fired) { fired = true; action() }
                true
            }
            ev.type == KeyEventType.KeyUp && fired -> { fired = false; true }
            else -> false
        }
    }
}

/**
 * Zurück schließt ein Overlay mit EINEM Druck. Ohne das verschiebt Compose beim ersten
 * Druck nur den Fokus aus der Liste (Markierung weg) und erst der zweite schließt.
 */
private fun Modifier.backCloses(onBack: () -> Unit) = onPreviewKeyEvent { ev ->
    if (ev.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_BACK) return@onPreviewKeyEvent false
    if (ev.type == KeyEventType.KeyUp && !ev.nativeKeyEvent.isCanceled) onBack()
    true
}

private val BAR_OVERLAYS = setOf(Overlay.NONE, Overlay.INFO, Overlay.INFO_FULL)

/** Nach so langer Zeit ohne Taste schließen sich Listen und Menüs von selbst. */
private val OVERLAY_TIMEOUT_MS = mapOf(
    Overlay.LIST to 15_000L,
    Overlay.BANNER to 15_000L,
    Overlay.MENU to 20_000L,
    Overlay.AUDIO to 20_000L,
    Overlay.SUBTITLES to 20_000L,
)

/** Tasten bei Filmen/Folgen: ◀ ▶ spulen (gedrückt halten = schneller), OK = Pause/Leiste. */
private fun handleVodKey(code: Int, repeat: Int, ui: PlayerUi, vm: PlayerViewModel): Boolean {
    // „Nächste Folge in … s“: OK startet sie sofort.
    if (ui.nextUpSecs != null && (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
        vm.nextEpisode()
        return true
    }
    val step = when {
        repeat > 20 -> 60_000L
        repeat > 5 -> 30_000L
        else -> 10_000L
    }
    when (code) {
        KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> vm.seekBy(-step)
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> vm.seekBy(step)
        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> when {
            ui.engine.status == EngineStatus.FAILED -> vm.retry()
            ui.overlay == Overlay.NONE -> vm.showOverlay(Overlay.INFO)
            else -> vm.togglePause()
        }
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> vm.togglePause()
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_INFO -> vm.showOverlay(Overlay.INFO)
        KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_CHANNEL_UP -> vm.nextEpisode()
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS -> vm.showOverlay(Overlay.MENU)
        KeyEvent.KEYCODE_CAPTIONS -> vm.showOverlay(Overlay.SUBTITLES)
        KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> vm.showOverlay(Overlay.AUDIO)
        else -> return false
    }
    return true
}

/** `true`, solange der Player abspielt (für das Ausblenden der Leiste). */
@Composable
private fun produceIsPlaying(engine: PlayerEngine?): androidx.compose.runtime.State<Boolean> {
    val state = remember(engine) { mutableStateOf(engine?.player?.playWhenReady ?: true) }
    DisposableEffect(engine) {
        val p = engine?.player
        val l = object : androidx.media3.common.Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { state.value = playWhenReady }
        }
        p?.addListener(l)
        onDispose { p?.removeListener(l) }
    }
    return state
}

private fun clock(ms: Long): String {
    val t = (ms / 1000).coerceAtLeast(0)
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}

/** Leiste für Filme/Folgen: Titel, Fortschritt, Zeit; Knöpfe auf dem Handy. */
@OptIn(UnstableApi::class)
@Composable
private fun VodBar(ui: PlayerUi, engine: PlayerEngine?, isTv: Boolean, vm: PlayerViewModel, modifier: Modifier) {
    val v = ui.vod ?: return
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    var paused by remember { mutableStateOf(false) }
    LaunchedEffect(engine) {
        while (true) {
            engine?.player?.let { pos = it.currentPosition; dur = it.duration.coerceAtLeast(0); paused = !it.playWhenReady }
            delay(500)
        }
    }
    val name = vodDisplayName(v.item.name).name
    Column(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xC0000000))))
            .padding(horizontal = 32.dp, vertical = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(v.episode?.let { "S${it.season} E${it.number} · ${it.title}" } ?: name, color = Color.White, fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (v.episode != null) Text(name, color = Color.LightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (paused) Badge("❚❚ Pause")
        }
        Spacer(Modifier.padding(3.dp))
        Box(Modifier.fillMaxWidth().size(height = 4.dp, width = 0.dp).clip(RoundedCornerShape(2.dp)).background(Color(0x40FFFFFF))) {
            if (dur > 0) Box(Modifier.fillMaxHeight().fillMaxWidth((pos.toFloat() / dur).coerceIn(0f, 1f)).background(Accent))
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(clock(pos), color = Color.White, fontSize = 13.sp)
            Spacer(Modifier.weight(1f))
            if (dur > 0) Text("−${clock(dur - pos)} · ${clock(dur)}", color = Color.LightGray, fontSize = 13.sp)
        }
        if (isTv) {
            Text("◀ ▶ spulen (halten = schneller) · OK Pause · ☰ Menü (Ton, Untertitel, Lip-Sync)" + if (v.nextEpisode != null) " · CH+ nächste Folge" else "",
                color = Color.Gray, fontSize = 12.sp)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 4.dp)) {
                SubtleText("−10 s") { vm.seekBy(-10_000) }
                SubtleText(if (paused) "▶" else "❚❚") { vm.togglePause() }
                SubtleText("+10 s") { vm.seekBy(10_000) }
                if (v.nextEpisode != null) SubtleText("Nächste Folge") { vm.nextEpisode() }
                SubtleIcon(Icons.Filled.Menu, "Menü") { vm.showOverlay(Overlay.MENU) }
            }
        }
    }
}

@Composable
private fun SubtleText(label: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(20.dp)).background(Color(0x40000000)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp) }
}

@Composable
private fun FullscreenEffect(isTv: Boolean) {
    val view = LocalView.current
    val activity = LocalActivity.current
    DisposableEffect(Unit) {
        val window = activity?.window
        val ctrl = window?.let { WindowCompat.getInsetsController(it, view) }
        ctrl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctrl?.hide(WindowInsetsCompat.Type.systemBars())
        val oldOrientation = activity?.requestedOrientation
        if (!isTv) activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            ctrl?.show(WindowInsetsCompat.Type.systemBars())
            if (!isTv && oldOrientation != null) activity.requestedOrientation = oldOrientation
        }
    }
}

@Composable
private fun LifecycleEffect(vm: PlayerViewModel) {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_STOP -> vm.onAppStop()
                Lifecycle.Event.ON_START -> vm.onAppStart()
                else -> Unit
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
}

@Composable
private fun StatusOverlay(st: EngineState, modifier: Modifier) {
    when (st.status) {
        EngineStatus.CONNECTING -> CircularProgressIndicator(modifier, color = Accent)
        EngineStatus.RECONNECTING -> Column(modifier.background(Scrim, RoundedCornerShape(12.dp)).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = Accent)
            Spacer(Modifier.padding(6.dp))
            Text("Verbindung unterbrochen – Versuch ${st.attempt}", color = Color.White)
            st.error?.let { Text(it, color = Color.LightGray, style = MaterialTheme.typography.bodySmall) }
        }
        EngineStatus.FAILED -> Column(modifier.background(Scrim, RoundedCornerShape(12.dp)).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(st.error ?: "Wiedergabe nicht möglich", color = Color.White)
            Text("OK = erneut versuchen · ▲▼ = anderer Sender", color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
        }
        else -> Unit
    }
}

private fun resolutionLabel(f: Format?): String? {
    val h = f?.height?.takeIf { it > 0 } ?: return null
    return when {
        h >= 2000 -> "4K"
        h >= 1000 -> "FHD"
        h >= 700 -> "HD"
        else -> "SD"
    }
}

/**
 * Info-Leiste Live-TV: kompakt (Sender, laufende Sendung, Fortschritt, Danach) mit
 * leichtem Verlauf. Mit `full` (zweites OK) zusätzlich Beschreibung, Kennzeichen und Tastenhilfe.
 */
@OptIn(UnstableApi::class)
@Composable
private fun InfoBar(ui: PlayerUi, engine: PlayerEngine?, isTv: Boolean, vm: PlayerViewModel, nowNext: Map<String, NowNext>, full: Boolean, modifier: Modifier) {
    val ch = ui.channel ?: return
    val nn = ch.tvgId?.let { nowNext[it.lowercase()] }
    val now = rememberNow()
    val time = remember(ui.index) { SimpleDateFormat("HH:mm", Locale.GERMANY).format(Date()) }
    val name = remember(ch.name) { displayName(ch.name) }
    val quality = resolutionLabel(engine?.player?.videoFormat)
    Column(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xB0000000))))
            .padding(start = 28.dp, end = 28.dp, top = 28.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ui.numberOf(ui.groupIndex, ui.index)?.let {
                Text("$it", color = Accent, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(10.dp))
            }
            ChannelLogo(ch.logo, ch.name, if (full) 56.dp else 36.dp)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(name.name, color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    (quality ?: name.tags.firstOrNull())?.let { Spacer(Modifier.width(6.dp)); Badge(it) }
                    if (full) {
                        engine?.player?.videoFormat?.frameRate?.takeIf { it > 0f }?.let { Spacer(Modifier.width(4.dp)); Badge("${it.roundToInt()} FPS") }
                        audioLabel(engine?.player?.audioFormat?.channelCount)?.let { Spacer(Modifier.width(4.dp)); Badge(it) }
                    }
                    if (ui.prefs.favorite) Text("  ★", color = Accent, fontSize = 13.sp)
                }
                val p = nn?.current
                if (p != null) {
                    Text("${hhmm(p.start)}–${hhmm(p.stop)}  ${p.title}  · noch ${((p.stop - now) / 60).coerceAtLeast(0)} min",
                        color = Color(0xFFDDDDDD), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Text(ui.group?.let { if (it.special || it.name == null) it.title else displayName(it.name).name }.orEmpty(),
                        color = Color.LightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(time, color = Color.White, fontSize = 16.sp)
        }
        nn?.current?.let { p -> ProgrammeProgress(p, now, Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp)) }
        nn?.next?.let { p ->
            Text("Danach ${hhmm(p.start)}  ${p.title}", color = Color.Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (full) {
            nn?.current?.description?.let {
                Text(it, color = Color.LightGray, fontSize = 13.sp, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                val delayMs = if (ui.globalDelay.enabled) ui.globalDelay.ms else ui.prefs.audioDelayMs
                if (delayMs != 0) Badge("Lip-Sync ${signed(delayMs)} ms")
                ui.sleepEndsAtMs?.let { Badge("Sleep ${((it - System.currentTimeMillis()) / 60_000) + 1} min") }
                if (ui.settings.preferSoftwareDecoder) Badge("SW-Decoder")
                engine?.audioOutput?.let { Badge("Ton: $it") }
            }
            if (isTv) {
                Text("▼ EPG/Verlauf/letzte Sender · ▲ Sender · ◀ Senderliste · ▶ Letzter Sender · OK Liste · ☰ Menü",
                    color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }
        // Kachelreihe wie bei großen IPTV-Apps: EPG, Verlauf, zuletzt gesehene Sender.
        if (full || !isTv) BannerTiles(ui, vm, nowNext, now, focused = ui.overlay == Overlay.BANNER, Modifier.padding(top = 10.dp))
        if (!isTv) {
            // Dezente runde Symbol-Knöpfe (Handy): klein, halbtransparent, ohne Rahmen.
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 6.dp)) {
                SubtleIcon(Icons.Filled.KeyboardArrowDown, "Sender runter") { vm.zap(-1) }
                SubtleIcon(Icons.Filled.KeyboardArrowUp, "Sender hoch") { vm.zap(+1) }
                SubtleIcon(Icons.AutoMirrored.Filled.List, "Senderliste") { vm.showOverlay(Overlay.LIST) }
                SubtleIcon(Icons.AutoMirrored.Filled.ArrowBack, "Letzter Sender", vm::lastChannel)
                SubtleIcon(Icons.Filled.Menu, "Menü") { vm.showOverlay(Overlay.MENU) }
            }
        }
    }
}

private fun audioLabel(channels: Int?): String? = when (channels) {
    null, 0 -> null
    1 -> "MONO"
    2 -> "STEREO"
    6 -> "5.1"
    8 -> "7.1"
    else -> "$channels CH"
}

/**
 * Kacheln unter der Info-Leiste: EPG, Verlauf und die zuletzt gesehenen Sender
 * (Logo, laufende Sendung, Fortschritt). Mit Fernbedienung: ▼ aus der großen Leiste
 * hinein, ◀▶ wählen, OK öffnet/schaltet um, ▲ zurück. Ohne Taste 15 s → ausblenden.
 */
@Composable
private fun BannerTiles(ui: PlayerUi, vm: PlayerViewModel, nowNext: Map<String, NowNext>, now: Long, focused: Boolean, modifier: Modifier) {
    val recent by vm.recent.collectAsStateWithLifecycle()
    val others = remember(recent, ui.channel?.url) { recent.filter { it.url != ui.channel?.url } }
    val first = remember { FocusRequester() }
    var lastKey by remember { mutableLongStateOf(0L) }
    if (focused) {
        LaunchedEffect(Unit) { withFrameNanos { }; runCatching { first.requestFocus() } }
        LaunchedEffect(lastKey) { delay(15_000); vm.hideOverlay() }
    }
    LazyRow(
        modifier.fillMaxWidth().backCloses(vm::hideOverlay).onPreviewKeyEvent { ev ->
            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            lastKey = System.nanoTime()
            if (ev.nativeKeyEvent.keyCode == KeyEvent.KEYCODE_DPAD_UP) { vm.showOverlay(Overlay.INFO_FULL); true } else false
        },
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { BannerTile(onClick = { vm.showOverlay(Overlay.GUIDE) }, modifier = Modifier.focusRequester(first)) { TileLabel("📅", "EPG") } }
        item { BannerTile(onClick = vm::showRecentList) { TileLabel("🕘", "Verlauf") } }
        items(others, key = { it.url }) { c ->
            BannerTile(onClick = { vm.playRecent(c) }) {
                val p = c.tvgId?.let { nowNext[it.lowercase()] }?.current
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChannelLogo(c.logo, c.name, 28.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(displayName(c.name).name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(p?.title ?: "Keine Information", color = Color(0xFFCCCCCC), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp))
                if (p != null) ProgrammeProgress(p, now, Modifier.fillMaxWidth().padding(top = 4.dp))
            }
        }
    }
}

@Composable
private fun TileLabel(icon: String, text: String) {
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(icon, fontSize = 22.sp)
        Text(text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun BannerTile(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(8.dp)
    Column(
        modifier.width(150.dp).height(78.dp).clip(shape)
            .background(if (focused) Accent.copy(alpha = 0.45f) else Color(0x66000000))
            .then(if (focused) Modifier.border(2.dp, Accent, shape) else Modifier)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        content = content,
    )
}

@Composable
private fun SubtleIcon(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(36.dp).clip(CircleShape).background(Color(0x40000000)).clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = Color.White.copy(alpha = 0.7f), modifier = Modifier.size(20.dp))
    }
}

private fun signed(v: Int) = if (v > 0) "+$v" else "$v"

@Composable
private fun Badge(text: String) {
    Text(text, color = Color.White, style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.background(Color(0x40FFFFFF), RoundedCornerShape(4.dp)).padding(horizontal = 6.dp, vertical = 2.dp))
}

/** Zeile mit sichtbarem Fokus (Fernbedienung). */
@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
private fun OverlayRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    selected: Boolean = false,
    onLongClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val bg = when {
        focused -> Accent.copy(alpha = 0.45f)
        selected -> Color(0x33FFFFFF)
        else -> Color.Transparent
    }
    Row(
        modifier.fillMaxWidth()
            .background(bg, RoundedCornerShape(6.dp))
            .then(if (onLongClick != null) Modifier.longOkKey(onLongClick) else Modifier)
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick, onLongClick = onLongClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) { content() }
}

@Composable
private fun ChannelListOverlay(ui: PlayerUi, vm: PlayerViewModel, nowNext: Map<String, NowNext>, modifier: Modifier) {
    val now = rememberNow()
    val state = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val target = if (ui.listGroupIndex == ui.groupIndex) ui.index.coerceAtLeast(0) else 0
    val wrap = rememberWrapFocus(state)
    LaunchedEffect(ui.listGroupIndex, ui.listChannels.size) {
        if (ui.listChannels.isEmpty()) return@LaunchedEffect
        state.scrollToItem((target - 3).coerceAtLeast(0))
        withFrameNanos { }
        runCatching { focus.requestFocus() }
    }
    val g = ui.lineup.getOrNull(ui.listGroupIndex)
    Column(
        modifier.fillMaxHeight().width(420.dp).background(Scrim).padding(12.dp)
            .backCloses(vm::hideOverlay)
            // ◀ ▶ wechseln die Gruppe.
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> { vm.browseGroup(-1); true }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { vm.browseGroup(+1); true }
                    else -> false
                }
            },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("◀", color = Accent, modifier = Modifier.clickable { vm.browseGroup(-1) }.padding(8.dp))
            Text(
                g?.title.orEmpty(),
                color = Color.White, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text("▶", color = Accent, modifier = Modifier.clickable { vm.browseGroup(+1) }.padding(8.dp))
        }
        if (ui.listChannels.isEmpty()) Text("Keine Sender", color = Color.LightGray, modifier = Modifier.padding(12.dp))
        LazyColumn(wrap.list(ui.listChannels.size), state = state) {
            itemsIndexed(ui.listChannels, key = { i, c -> "$i|${c.url}" }) { i, c ->
                val playing = ui.listGroupIndex == ui.groupIndex && i == ui.index
                OverlayRow(
                    onClick = { vm.playFromList(i) },
                    onLongClick = { vm.toggleFavoriteOf(c) },
                    selected = playing,
                    modifier = wrap.item(i, ui.listChannels.size).then(if (i == target) Modifier.focusRequester(focus) else Modifier),
                ) {
                    ui.numberOf(ui.listGroupIndex, i)?.let {
                        Text("$it", color = Accent, modifier = Modifier.width(56.dp), maxLines = 1)
                    }
                    ChannelLogo(c.logo, c.name, 32.dp)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(c.name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        c.tvgId?.let { nowNext[it.lowercase()] }?.let { NowLine(it.current, it.next, now) }
                    }
                }
            }
        }
    }
}

private val ASPECT_NAMES = listOf("Einpassen", "Zoom", "Strecken")
private val BUFFER_NAMES = listOf("Schnell umschalten", "Ausgewogen", "Maximale Stabilität")

@Composable
private fun MenuOverlay(ui: PlayerUi, tracks: Tracks, vm: PlayerViewModel, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    val s = ui.settings
    val sleep = ui.sleepEndsAtMs?.let { "${((it - System.currentTimeMillis()) / 60_000) + 1} min" } ?: "Aus"
    Column(modifier.fillMaxHeight().width(400.dp).background(Scrim).padding(12.dp).backCloses(vm::hideOverlay)) {
        Text("Menü", color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp))
        LazyColumn {
            item {
                MenuRow("Audiospur", selectedTrackName(tracks, C.TRACK_TYPE_AUDIO) ?: "Standard", Modifier.focusRequester(focus)) {
                    vm.showOverlay(Overlay.AUDIO)
                }
            }
            item { MenuRow("Untertitel", selectedTrackName(tracks, C.TRACK_TYPE_TEXT) ?: "Aus") { vm.showOverlay(Overlay.SUBTITLES) } }
            item {
                // Lip-Sync: − und + per ◀ ▶ erreichbar, gemerkt pro Sender.
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text("Audio-Versatz (Lip-Sync)", color = Color.White)
                        val delayMs = if (ui.globalDelay.enabled) ui.globalDelay.ms else ui.prefs.audioDelayMs
                        val scope = when {
                            ui.globalDelay.enabled -> " (alle Sender)"
                            ui.vod != null -> " (für diesen Titel)"
                            else -> " (dieser Sender)"
                        }
                        Text("${signed(delayMs)} ms · + = Ton später$scope", color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                    }
                    SmallButton("−") { vm.changeAudioDelay(-1) }
                    SmallButton("0") { vm.resetAudioDelay() }
                    SmallButton("+") { vm.changeAudioDelay(+1) }
                }
            }
            item {
                MenuRow("Lip-Sync gilt für", if (ui.globalDelay.enabled) "Alle Sender" else "Jeden Sender einzeln") { vm.toggleGlobalDelay() }
            }
            if (ui.vod == null) {
                item {
                    if (ui.timeshift == null) MenuRow("Pause (Timeshift)", "⏸") { vm.pauseLive() }
                    else MenuRow("Zurück zu Live", "Timeshift beenden") { vm.goLive() }
                }
                item { MenuRow("TV-Guide", "") { vm.showOverlay(Overlay.GUIDE) } }
                item { MenuRow("Letzter Sender", "▶") { vm.lastChannel(); vm.showOverlay(Overlay.INFO) } }
                item { MenuRow("Favorit", if (ui.prefs.favorite) "★ Ja" else "Nein") { vm.toggleFavorite() } }
            } else {
                ui.vod.nextEpisode?.let { n -> item { MenuRow("Nächste Folge", "S${n.season} E${n.number}") { vm.nextEpisode() } } }
                item { MenuRow("10 Minuten zurück", "") { vm.seekBy(-600_000) } }
                item { MenuRow("10 Minuten vor", "") { vm.seekBy(600_000) } }
            }
            item { MenuRow("Bildformat", ASPECT_NAMES[s.aspectMode.toInt().coerceIn(0, 2)]) { vm.cycleAspect() } }
            item { MenuRow("Sleep-Timer", sleep) { vm.cycleSleep() } }
            item { MenuRow("Stream-Infos", if (ui.showStats) "An" else "Aus") { vm.toggleStats() } }
            item { MenuRow("Decoder", if (s.preferSoftwareDecoder) "Software" else "Hardware") { vm.toggleDecoder() } }
            item { MenuRow("Puffer", BUFFER_NAMES[s.bufferProfile.toInt().coerceIn(0, 2)]) { vm.cycleBuffer() } }
            if (ui.vod == null) {
                item { MenuRow("Kanalwechsel umkehren", if (s.reverseZapping) "An" else "Aus") { vm.toggleReverse() } }
                item { MenuRow("Beim Start letzten Sender", if (s.resumeLastChannel) "An" else "Aus") { vm.toggleResume() } }
            }
            item { MenuRow("Player schließen", "") { vm.close() } }
        }
    }
}

@Composable
private fun MenuRow(title: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    OverlayRow(onClick = onClick, modifier = modifier) {
        Text(title, color = Color.White, modifier = Modifier.weight(1f))
        Text(value, color = Accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SmallButton(label: String, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Text(
        label, color = Color.White, fontSize = 20.sp,
        modifier = Modifier.padding(horizontal = 3.dp)
            .background(if (focused) Accent.copy(alpha = 0.6f) else Color(0x33FFFFFF), RoundedCornerShape(6.dp))
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 6.dp),
    )
}

private fun trackName(f: Format, n: Int): String {
    val lang = f.language?.takeIf { it != "und" && it.isNotBlank() }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale.GERMANY).ifBlank { it } }
    val parts = listOfNotNull(
        f.label ?: lang ?: "Spur $n",
        lang?.takeIf { f.label != null && f.label != it },
        when (f.channelCount) { 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> null },
        f.sampleMimeType?.substringAfter('/')?.uppercase(Locale.ROOT),
    )
    return parts.joinToString(" · ")
}

private fun selectedTrackName(tracks: Tracks, type: Int): String? {
    var n = 0
    for (g in tracks.groups) {
        if (g.type != type) continue
        for (i in 0 until g.length) {
            n++
            if (g.isTrackSelected(i)) return trackName(g.getTrackFormat(i), n)
        }
    }
    return null
}

@Composable
private fun TrackOverlay(type: Int, tracks: Tracks, vm: PlayerViewModel, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    val entries = buildList {
        var n = 0
        for (g in tracks.groups) {
            if (g.type != type) continue
            for (i in 0 until g.length) {
                n++
                if (g.isTrackSupported(i)) add(Triple(g, i, trackName(g.getTrackFormat(i), n)))
            }
        }
    }
    Column(modifier.fillMaxHeight().width(400.dp).background(Scrim).padding(12.dp).backCloses { vm.showOverlay(Overlay.MENU) }) {
        Text(if (type == C.TRACK_TYPE_AUDIO) "Audiospur" else "Untertitel", color = Color.White,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp))
        LazyColumn {
            if (type == C.TRACK_TYPE_TEXT) {
                item {
                    val off = entries.none { it.first.isTrackSelected(it.second) }
                    OverlayRow(onClick = { vm.selectTrack(type, null, 0) }, selected = off, modifier = Modifier.focusRequester(focus)) {
                        Text("Aus", color = Color.White)
                    }
                }
            }
            if (entries.isEmpty()) item { Text("Keine Spuren im Stream", color = Color.LightGray, modifier = Modifier.padding(12.dp)) }
            itemsIndexed(entries) { idx, (g, i, name) ->
                val mod = if (type == C.TRACK_TYPE_AUDIO && idx == 0) Modifier.focusRequester(focus) else Modifier
                OverlayRow(onClick = { vm.selectTrack(type, g, i) }, selected = g.isTrackSelected(i), modifier = mod) {
                    Text(name, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
private fun StatsPanel(engine: PlayerEngine, modifier: Modifier) {
    var lines by remember { mutableStateOf(emptyList<String>()) }
    LaunchedEffect(engine) {
        while (true) {
            val p = engine.player
            val v = p.videoFormat
            val a = p.audioFormat
            lines = buildList {
                v?.let {
                    add("Video: ${it.width}×${it.height}" + (if (it.frameRate > 0) " @ ${"%.2f".format(Locale.ROOT, it.frameRate)} fps" else "") +
                        " · ${it.sampleMimeType?.substringAfter('/') ?: "?"}")
                    if (it.bitrate > 0) add("Video-Bitrate: ${it.bitrate / 1000} kbit/s")
                }
                engine.videoDecoderName?.let { add("Decoder: $it") }
                a?.let { add("Audio: ${it.sampleMimeType?.substringAfter('/') ?: "?"} · ${it.channelCount} Kanäle · ${it.sampleRate} Hz") }
                engine.audioOutput?.let { add("Tonausgabe: $it") }
                add("Bandbreite: ${engine.bandwidthMeter.bitrateEstimate / 1000} kbit/s")
                add("Puffer: ${"%.1f".format(Locale.ROOT, p.totalBufferedDuration / 1000.0)} s")
                add("Verworfene Bilder: ${engine.droppedFrames} · Neuverbindungen: ${engine.reconnects}")
            }
            delay(1_000)
        }
    }
    Column(modifier.background(Scrim, RoundedCornerShape(8.dp)).padding(12.dp)) {
        lines.forEach { Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall) }
    }
}
