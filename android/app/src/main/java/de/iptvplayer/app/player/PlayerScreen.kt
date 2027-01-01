package de.iptvplayer.app.player

import de.iptvplayer.app.ui.full
import de.iptvplayer.app.ui.successPulse
import de.iptvplayer.app.ui.pressScale
import de.iptvplayer.app.ui.panelExit
import de.iptvplayer.app.ui.panelEnter
import androidx.compose.runtime.key
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedContent
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.Dispatchers
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.produceState
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import de.iptvplayer.app.Lang
import androidx.compose.runtime.mutableLongStateOf
import kotlin.math.roundToInt
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.aspectRatio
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
import androidx.media3.ui.PlayerView
import de.iptvplayer.app.ui.ChannelLogo
import de.iptvplayer.app.ui.GuideScreen
import de.iptvplayer.app.ui.NowLine
import de.iptvplayer.app.ui.ProgrammeProgress
import de.iptvplayer.app.ui.hhmm
import de.iptvplayer.app.ui.rememberNow
import de.iptvplayer.app.ui.rememberWrapFocus
import de.iptvplayer.core.NowNext
import de.iptvplayer.app.ui.cachedDisplayName
import de.iptvplayer.app.ui.cachedVodDisplayName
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
    val pip by vm.pictureInPicture.collectAsStateWithLifecycle()

    FullscreenEffect(isTv)
    MatchFrameRate(engine?.player, ui.vod?.url ?: (ui.standby ?: ui.channel)?.url, isTv && ui.settings.matchFrameRate)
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

    val playing by produceIsPlaying(engine)
    LaunchedEffect(ui.overlay, ui.index, ui.groupIndex, playing) {
        when (ui.overlay) {
            Overlay.INFO -> if (ui.vod == null || playing) { delay(if (isTv) 4_000 else 3_000); vm.hideOverlay() }
            Overlay.INFO_FULL -> { delay(10_000); vm.hideOverlay() }
            else -> Unit
        }
    }
    LaunchedEffect(ui.message) { if (ui.message != null) { delay(3_000); vm.clearMessage() } }

    var lastInput by remember { mutableLongStateOf(0L) }
    LaunchedEffect(ui.overlay, lastInput) {
        val timeout = OVERLAY_TIMEOUT_MS[ui.overlay] ?: return@LaunchedEffect
        delay(timeout)
        vm.hideOverlay()
    }

    LaunchedEffect(ui.overlay) {
        if (ui.overlay in BAR_OVERLAYS) {
            withFrameNanos { }
            runCatching { rootFocus.requestFocus() }
        }
    }

    val current by rememberUpdatedState(ui)
    val lastBar = remember { mutableStateOf(Overlay.INFO) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onPreviewKeyEvent { lastInput = System.currentTimeMillis(); false }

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
        val keepOn = playing && ui.engine.status != EngineStatus.FAILED && ui.engine.status != EngineStatus.IDLE
        val aspect = ui.settings.aspectMode.toInt()
        val resize = AspectMode.resizeMode(aspect)
        val forced = AspectMode.forcedRatio(aspect)
        val viewModifier = if (forced != null) Modifier.align(Alignment.Center).aspectRatio(forced) else Modifier.fillMaxSize()
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    isFocusable = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)

                    setKeepContentOnPlayerReset(true)
                }
            },
            update = { v ->
                if (v.player !== engine?.player) v.player = engine?.player
                v.resizeMode = resize
                v.keepScreenOn = keepOn
            },
            onRelease = { it.player = null },
            modifier = viewModifier,
        )

        StatusOverlay(ui.engine, Modifier.align(Alignment.Center))
        if (pip) return@Box
        if (ui.showStats) engine?.let { StatsPanel(it, Modifier.align(Alignment.TopStart).padding(24.dp)) }
        if (ui.digits.isNotEmpty()) {
            Text(
                ui.digits, color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.TopEnd).padding(32.dp).background(Scrim, RoundedCornerShape(12.dp)).padding(16.dp),
            )
        }
        ui.message?.let {
            key(it) {
                Text(it, color = Color.White, modifier = Modifier.align(Alignment.TopCenter).padding(24.dp).successPulse(it == ui.success)
                    .background(Scrim, RoundedCornerShape(8.dp)).padding(12.dp))
            }
        }
        ui.timeshift?.let { ts ->
            val text = if (ts.waiting || ui.paused) {
                str(R.string.paused_timeshift_buffering, clock(ts.bufferedSecs * 1000L)) + if (isTv) str(R.string.ok_resume) else ""
            } else {
                str(R.string.behind_live, clock(ts.behindSecs * 1000L)) + if (isTv) str(R.string.seek_ok_pause_back_to) else ""
            }
            Text(text, color = Color.White, fontSize = 14.sp,
                modifier = Modifier.align(Alignment.TopStart).padding(24.dp).background(Scrim, RoundedCornerShape(8.dp))
                    .clickable { vm.pauseLive() }.padding(horizontal = 12.dp, vertical = 8.dp))
        }
        if (ui.vod == null && ui.timeshift == null && ui.paused) {
            Text(str(R.string.pause) + if (isTv) str(R.string.ok_resume) else "", color = Color.White, fontSize = 14.sp,
                modifier = Modifier.align(Alignment.TopStart).padding(24.dp).background(Scrim, RoundedCornerShape(8.dp))
                    .clickable { vm.pauseLive() }.padding(horizontal = 12.dp, vertical = 8.dp))
        }
        val next = ui.vod?.nextEpisode
        if (ui.nextUpSecs != null && next != null) {
            Column(
                Modifier.align(Alignment.TopEnd).padding(32.dp).background(Scrim, RoundedCornerShape(12.dp))
                    .clickable { vm.nextEpisode() }.padding(16.dp),
            ) {
                Text(str(R.string.next_episode_in_s, ui.nextUpSecs), color = Accent, fontWeight = FontWeight.SemiBold)
                Text("S${next.season} E${next.number} · ${next.title}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (isTv) str(R.string.ok_now_back_dismiss) else str(R.string.tap_now), color = Color.LightGray, fontSize = 12.sp)
            }
        }

        if (ui.overlay in INFO_BARS) lastBar.value = ui.overlay
        val bar = lastBar.value
        val slot = if (ui.overlay in INFO_BARS) Overlay.INFO else ui.overlay
        AnimatedContent(
            remember(slot) { Panel(slot) },
            Modifier.fillMaxSize(),
            transitionSpec = {
                val enter = panelSide(targetState.overlay)
                val exit = panelSide(initialState.overlay)
                panelEnter(enter.first, enter.second) togetherWith panelExit(exit.first, exit.second) using null
            },
            label = "overlay",
        ) { shown ->
            Box(Modifier.fillMaxSize()) {
                when (shown.overlay) {
                    Overlay.INFO, Overlay.INFO_FULL, Overlay.BANNER -> if (ui.vod != null) VodBar(ui, engine, isTv, vm, Modifier.align(Alignment.BottomCenter))
                        else InfoBar(ui, engine, isTv, vm, nowNext, full = bar != Overlay.INFO, Modifier.align(Alignment.BottomCenter))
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
                    Overlay.MENU -> MenuOverlay(ui, tracks, vm, isTv, Modifier.align(Alignment.CenterEnd))
                    Overlay.AUDIO -> TrackOverlay(C.TRACK_TYPE_AUDIO, tracks, vm, Modifier.align(Alignment.CenterEnd))
                    Overlay.SUBTITLES -> TrackOverlay(C.TRACK_TYPE_TEXT, tracks, vm, Modifier.align(Alignment.CenterEnd))
                    Overlay.NONE -> Unit
                }
            }
        }
    }
}

private fun handleKey(code: Int, repeat: Int, ui: PlayerUi, vm: PlayerViewModel): Boolean {
    if (ui.timeshift != null) {
        val step = if (repeat > 5) 30_000L else 10_000L
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { if (!ui.timeshift.waiting) vm.seekBy(-step); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (!ui.timeshift.waiting) vm.seekBy(step); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> { vm.pauseLive(); return true }
        }
    }
    if (ui.timeshift == null && ui.paused && code in RESUME_KEYS) {
        vm.pauseLive()
        return true
    }
    when (code) {
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> vm.zap(+1)

        KeyEvent.KEYCODE_DPAD_DOWN -> if (ui.overlay == Overlay.INFO_FULL) vm.showOverlay(Overlay.BANNER) else vm.zap(-1)
        KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> vm.zap(-1)

        KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> when {
            ui.digits.isNotEmpty() -> vm.commitDigits()
            ui.engine.status == EngineStatus.FAILED -> vm.retry()
            ui.overlay == Overlay.INFO -> vm.showOverlay(Overlay.INFO_FULL)
            ui.overlay == Overlay.INFO_FULL -> vm.showOverlay(Overlay.LIST)
            else -> vm.showOverlay(Overlay.INFO)
        }

        KeyEvent.KEYCODE_DPAD_LEFT -> vm.showOverlay(Overlay.LIST)

        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_LAST_CHANNEL -> vm.lastChannel()
        KeyEvent.KEYCODE_INFO -> vm.showOverlay(if (ui.overlay == Overlay.INFO) Overlay.INFO_FULL else Overlay.INFO)
        KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_TV_DATA_SERVICE -> vm.showOverlay(Overlay.GUIDE)
        KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_SETTINGS, KeyEvent.KEYCODE_TV_INPUT -> vm.showOverlay(Overlay.MENU)
        KeyEvent.KEYCODE_CAPTIONS -> vm.showOverlay(Overlay.SUBTITLES)
        KeyEvent.KEYCODE_MEDIA_AUDIO_TRACK -> vm.showOverlay(Overlay.AUDIO)

        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PAUSE -> vm.pauseLive()
        in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> vm.digit(code - KeyEvent.KEYCODE_0)
        in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> vm.digit(code - KeyEvent.KEYCODE_NUMPAD_0)
        else -> return false
    }
    return true
}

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

private fun Modifier.backCloses(onBack: () -> Unit) = onPreviewKeyEvent { ev ->
    if (ev.nativeKeyEvent.keyCode != KeyEvent.KEYCODE_BACK) return@onPreviewKeyEvent false
    if (ev.type == KeyEventType.KeyUp && !ev.nativeKeyEvent.isCanceled) onBack()
    true
}

private class Panel(val overlay: Overlay)

private val INFO_BARS = setOf(Overlay.INFO, Overlay.INFO_FULL, Overlay.BANNER)

private fun panelSide(overlay: Overlay): Pair<Int, Int> = when (overlay) {
    Overlay.LIST -> -1 to 0
    Overlay.MENU, Overlay.AUDIO, Overlay.SUBTITLES -> 1 to 0
    Overlay.INFO -> 0 to 1
    else -> 0 to 0
}

private val BAR_OVERLAYS = setOf(Overlay.NONE, Overlay.INFO, Overlay.INFO_FULL)

private val RESUME_KEYS = setOf(
    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
    KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
)

private val OVERLAY_TIMEOUT_MS = mapOf(
    Overlay.LIST to 15_000L,
    Overlay.BANNER to 15_000L,
    Overlay.MENU to 20_000L,
    Overlay.AUDIO to 20_000L,
    Overlay.SUBTITLES to 20_000L,
)

private fun handleVodKey(code: Int, repeat: Int, ui: PlayerUi, vm: PlayerViewModel): Boolean {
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
    val name = cachedVodDisplayName(v.item.name).name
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
            if (paused) Badge(str(R.string.pause))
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
            Text(str(R.string.seek_hold_faster_ok_pause) + if (v.nextEpisode != null) str(R.string.ch_next_episode) else "",
                color = Color.Gray, fontSize = 12.sp)
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.padding(top = 4.dp)) {
                SubtleText("−10 s") { vm.seekBy(-10_000) }
                SubtleText(if (paused) "▶" else "❚❚") { vm.togglePause() }
                SubtleText("+10 s") { vm.seekBy(10_000) }
                if (v.nextEpisode != null) SubtleText(str(R.string.next_episode)) { vm.nextEpisode() }
                SubtleIcon(Icons.Filled.Menu, str(R.string.menu)) { vm.showOverlay(Overlay.MENU) }
            }
        }
    }
}

@Composable
private fun SubtleText(label: String, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(20.dp)).background(Color(0x40000000)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) { Crossfade(label, animationSpec = tween(150), label = "subtleText") { Text(it, color = Color.White.copy(alpha = 0.8f), fontSize = 14.sp) } }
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
        EngineStatus.CONNECTING -> {
            var visible by remember { mutableStateOf(false) }
            LaunchedEffect(Unit) {
                delay(800)
                visible = true
            }
            if (visible) CircularProgressIndicator(modifier, color = Accent)
        }
        EngineStatus.RECONNECTING -> Column(modifier.background(Scrim, RoundedCornerShape(12.dp)).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = Accent)
            Spacer(Modifier.padding(6.dp))
            Text(str(R.string.connection_lost_attempt, st.attempt), color = Color.White)
            st.error?.let { Text(it, color = Color.LightGray, style = MaterialTheme.typography.bodySmall) }
        }
        EngineStatus.FAILED -> Column(modifier.background(Scrim, RoundedCornerShape(12.dp)).padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(st.error ?: str(R.string.playback_not_possible), color = Color.White)
            Text(str(R.string.ok_try_again_other_channel), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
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

@OptIn(UnstableApi::class)
@Composable
private fun InfoBar(ui: PlayerUi, engine: PlayerEngine?, isTv: Boolean, vm: PlayerViewModel, nowNext: Map<String, NowNext>, full: Boolean, modifier: Modifier) {
    val ch = ui.channel ?: return
    val nn = ch.tvgId?.let { nowNext[it.lowercase()] }
    val now = rememberNow()
    val time = remember(ui.index) { SimpleDateFormat("HH:mm", Locale.ROOT).format(Date()) }
    val name = remember(ch.name) { cachedDisplayName(ch.name) }
    val quality = resolutionLabel(engine?.player?.videoFormat)
    Column(
        modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xB0000000))))
            .padding(start = 28.dp, end = 28.dp, top = 28.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ui.numberOf(ui.groupIndex, ui.index, ch)?.let {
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
                    Text(str(R.string.min_left, hhmm(p.start), hhmm(p.stop), p.title, ((p.stop - now) / 60).coerceAtLeast(0)),
                        color = Color(0xFFDDDDDD), fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                } else {
                    Text(ui.group?.let { if (it.special || it.name == null) it.title else cachedDisplayName(it.name).full }.orEmpty(),
                        color = Color.LightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(time, color = Color.White, fontSize = 16.sp)
        }
        nn?.current?.let { p -> ProgrammeProgress(p, now, Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp)) }
        nn?.next?.let { p ->
            Text(str(R.string.next, hhmm(p.start), p.title), color = Color.Gray, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (full) {
            val description by produceState<String?>(null, ch.tvgId, nn?.current?.start) {
                val p = nn?.current
                val id = ch.tvgId
                value = if (p == null || id == null) null else withContext(Dispatchers.IO) { vm.programmes(id, p.start, p.stop) }.firstOrNull { it.start == p.start }?.description
            }
            description?.let {
                Text(it, color = Color.LightGray, fontSize = 13.sp, maxLines = 4, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(top = 6.dp)) {
                val delayMs = if (ui.globalDelay.enabled) ui.globalDelay.ms else ui.prefs.audioDelayMs
                if (delayMs != 0) Badge(str(R.string.lip_sync_ms, signed(delayMs)))
                ui.sleepEndsAtMs?.let { Badge(str(R.string.sleep_min, (it - System.currentTimeMillis() + 59_999) / 60_000)) }
                if (ui.settings.preferSoftwareDecoder) Badge(str(R.string.sw_decoder))
                engine?.audioOutput?.let { Badge(str(R.string.audio, it)) }
            }
            if (isTv) {
                Text(str(R.string.epg_history_recent_channels_channel),
                    color = Color.Gray, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
            }
        }

        if (full || !isTv) BannerTiles(ui, vm, nowNext, now, focused = ui.overlay == Overlay.BANNER, Modifier.padding(top = 10.dp))
        if (!isTv) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 6.dp)) {
                SubtleIcon(Icons.Filled.KeyboardArrowDown, str(R.string.channel_down)) { vm.zap(-1) }
                SubtleIcon(Icons.Filled.KeyboardArrowUp, str(R.string.channel_up)) { vm.zap(+1) }
                SubtleIcon(Icons.AutoMirrored.Filled.List, str(R.string.channel_list)) { vm.showOverlay(Overlay.LIST) }
                SubtleIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.last_channel), vm::lastChannel)
                SubtleIcon(Icons.Filled.Menu, str(R.string.menu)) { vm.showOverlay(Overlay.MENU) }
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
        item { BannerTile(onClick = { vm.showOverlay(Overlay.GUIDE) }, modifier = Modifier.focusRequester(first)) { TileLabel("📅", str(R.string.epg)) } }
        item { BannerTile(onClick = vm::showRecentList) { TileLabel("🕘", str(R.string.history)) } }
        items(others, key = { it.url }) { c ->
            BannerTile(onClick = { vm.playRecent(c) }) {
                val p = c.tvgId?.let { nowNext[it.lowercase()] }?.current
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ChannelLogo(c.logo, c.name, 28.dp)
                    Spacer(Modifier.width(6.dp))
                    Text(cachedDisplayName(c.name).name, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(p?.title ?: str(R.string.no_information), color = Color(0xFFCCCCCC), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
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
        modifier.width(150.dp).height(78.dp).pressScale(interaction).clip(shape)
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
            .pressScale(interaction)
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
    LaunchedEffect(state, ui.listGroupIndex) {
        snapshotFlow { state.firstVisibleItemIndex to state.layoutInfo.visibleItemsInfo.size }.distinctUntilChanged().collectLatest { (first, count) ->
            delay(100)
            vm.showListRange(first, first + count)
        }
    }
    val g = ui.lineup.getOrNull(ui.listGroupIndex)
    Column(
        modifier.fillMaxHeight().width(420.dp).background(Scrim).padding(12.dp)
            .backCloses(vm::hideOverlay)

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
        if (ui.listChannels.isEmpty()) Text(str(R.string.no_channels), color = Color.LightGray, modifier = Modifier.padding(12.dp))
        LazyColumn(wrap.list(ui.listChannels.size), state = state) {
            itemsIndexed(ui.listChannels, key = { i, c -> "$i|${c.url}" }) { i, c ->
                val playing = ui.listGroupIndex == ui.groupIndex && i == ui.index
                OverlayRow(
                    onClick = { vm.playFromList(i) },
                    onLongClick = { vm.toggleFavoriteOf(c) },
                    selected = playing,
                    modifier = wrap.item(i, ui.listChannels.size).then(if (i == target) Modifier.focusRequester(focus) else Modifier),
                ) {
                    ui.numberOf(ui.listGroupIndex, i, c)?.let {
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

private fun aspectName(i: Int) = str(listOf(R.string.fit, R.string.zoom, R.string.stretch, R.string.ratio_16_9, R.string.ratio_4_3)[i])
private fun bufferName(i: Int) = str(listOf(R.string.fast_switching, R.string.balanced, R.string.maximum_stability)[i])

@Composable
private fun MenuOverlay(ui: PlayerUi, tracks: Tracks, vm: PlayerViewModel, isTv: Boolean, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    val s = ui.settings
    var sleepOpen by remember { mutableStateOf(false) }
    val sleepFocus = remember { FocusRequester() }
    var sleepRefocus by remember { mutableStateOf(0) }
    LaunchedEffect(sleepRefocus) { if (sleepRefocus > 0) { withFrameNanos { }; runCatching { sleepFocus.requestFocus() } } }
    val sleep = ui.sleepEndsAtMs?.let { "${(it - System.currentTimeMillis() + 59_999) / 60_000} min" } ?: str(R.string.off)
    Column(modifier.fillMaxHeight().width(400.dp).background(Scrim).padding(12.dp).backCloses(vm::hideOverlay)) {
        Text(str(R.string.menu), color = Color.White, fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp))
        LazyColumn {
            item {
                MenuRow(str(R.string.audio_track), selectedTrackName(tracks, C.TRACK_TYPE_AUDIO) ?: str(R.string.default_label), Modifier.focusRequester(focus)) {
                    vm.showOverlay(Overlay.AUDIO)
                }
            }
            item { MenuRow(str(R.string.subtitles), selectedTrackName(tracks, C.TRACK_TYPE_TEXT) ?: str(R.string.off)) { vm.showOverlay(Overlay.SUBTITLES) } }
            item {
                Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(str(R.string.audio_offset_lip_sync), color = Color.White)
                        val delayMs = if (ui.globalDelay.enabled) ui.globalDelay.ms else ui.prefs.audioDelayMs
                        val scope = when {
                            ui.globalDelay.enabled -> str(R.string.all_channels)
                            ui.vod != null -> str(R.string.for_this_title)
                            else -> str(R.string.this_channel)
                        }
                        Text(str(R.string.ms_audio_later, signed(delayMs), scope), color = Color.LightGray, style = MaterialTheme.typography.bodySmall)
                    }
                    SmallButton("−") { vm.changeAudioDelay(-1) }
                    SmallButton("0") { vm.resetAudioDelay() }
                    SmallButton("+") { vm.changeAudioDelay(+1) }
                }
            }
            item {
                MenuRow(str(R.string.lip_sync_applies_to), if (ui.globalDelay.enabled) str(R.string.all_channels_2) else str(R.string.each_channel_separately)) { vm.toggleGlobalDelay() }
            }
            if (ui.vod == null) {
                item {
                    if (ui.timeshift == null) MenuRow(str(R.string.pause_timeshift), "⏸") { vm.pauseLive() }
                    else MenuRow(str(R.string.back_to_live), str(R.string.end_timeshift)) { vm.goLive() }
                }
                if (ui.archived) item { MenuRow(str(R.string.from_start), "↺") { vm.startOver() } }
                item { MenuRow(str(R.string.tv_guide), "") { vm.showOverlay(Overlay.GUIDE) } }
                item { MenuRow(str(R.string.last_channel), "▶") { vm.lastChannel(); vm.showOverlay(Overlay.INFO) } }
                item { MenuRow(str(R.string.favourite), if (ui.prefs.favorite) str(R.string.yes) else str(R.string.no), Modifier.successPulse(ui.prefs.favorite, atStart = false)) { vm.toggleFavorite() } }
                if (ui.canProtect) {
                    item { MenuRow(str(R.string.pin_protect_channel), if (ui.channelProtected) str(R.string.on) else str(R.string.off)) { vm.toggleProtect() } }
                }
            } else {
                ui.vod.nextEpisode?.let { n -> item { MenuRow(str(R.string.next_episode), str(R.string.s_e, n.season, n.number)) { vm.nextEpisode() } } }
                item { MenuRow(str(R.string.n_10_minutes_back), "") { vm.seekBy(-600_000) } }
                item { MenuRow(str(R.string.n_10_minutes_forward), "") { vm.seekBy(600_000) } }
            }
            item { MenuRow(str(R.string.aspect_ratio), aspectName(AspectMode.clamp(s.aspectMode.toInt()))) { vm.cycleAspect() } }
            item { MenuRow(str(R.string.sleep_timer), sleep, Modifier.focusRequester(sleepFocus)) { sleepOpen = !sleepOpen } }
            if (sleepOpen) {
                items(SLEEP_STEPS.toList()) { m ->
                    MenuRow("    " + if (m == 0) str(R.string.off) else str(R.string.sleep_option_min, m), if (ui.sleepEndsAtMs == null && m == 0) "✓" else "") {
                        vm.setSleep(m)
                        sleepOpen = false
                        sleepRefocus++
                    }
                }
            }
            item { MenuRow(str(R.string.stream_info), if (ui.showStats) str(R.string.on) else str(R.string.off)) { vm.toggleStats() } }
            item { MenuRow(str(R.string.decoder), if (s.preferSoftwareDecoder) str(R.string.software) else str(R.string.hardware)) { vm.toggleDecoder() } }
            item { MenuRow(str(R.string.buffer), bufferName(s.bufferProfile.toInt().coerceIn(0, 2))) { vm.cycleBuffer() } }
            if (isTv) item { MenuRow(str(R.string.match_frame_rate), if (s.matchFrameRate) str(R.string.on) else str(R.string.off)) { vm.toggleMatchFrameRate() } }
            if (ui.vod == null) {
                item { MenuRow(str(R.string.reverse_channel_zapping), if (s.reverseZapping) str(R.string.on) else str(R.string.off)) { vm.toggleReverse() } }
                item { MenuRow(str(R.string.last_channel_on_start), if (s.resumeLastChannel) str(R.string.on) else str(R.string.off)) { vm.toggleResume() } }
            }
            item { MenuRow(str(R.string.close_player), "") { vm.close() } }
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
    val lang = f.language?.takeIf { it != "und" && it.isNotBlank() }?.let { Locale.forLanguageTag(it).getDisplayLanguage(Lang.locale()).ifBlank { it } }
    val parts = listOfNotNull(
        f.label ?: lang ?: str(R.string.track, n),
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
        Text(if (type == C.TRACK_TYPE_AUDIO) str(R.string.audio_track) else str(R.string.subtitles), color = Color.White,
            fontWeight = FontWeight.Bold, modifier = Modifier.padding(8.dp))
        LazyColumn {
            if (type == C.TRACK_TYPE_TEXT) {
                item {
                    val off = entries.none { it.first.isTrackSelected(it.second) }
                    OverlayRow(onClick = { vm.selectTrack(type, null, 0) }, selected = off, modifier = Modifier.focusRequester(focus)) {
                        Text(str(R.string.off), color = Color.White)
                    }
                }
            }
            if (entries.isEmpty()) item { Text(str(R.string.no_tracks_in_the_stream), color = Color.LightGray, modifier = Modifier.padding(12.dp)) }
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
                    add(str(R.string.video, it.width, it.height) + (if (it.frameRate > 0) " @ ${"%.2f".format(Locale.ROOT, it.frameRate)} fps" else "") +
                        " · ${it.sampleMimeType?.substringAfter('/') ?: "?"}")
                    if (it.bitrate > 0) add(str(R.string.video_bitrate_kbit_s, it.bitrate / 1000))
                }
                engine.videoDecoderName?.let { add(str(R.string.decoder_2, it)) }
                a?.let { add(str(R.string.audio_channels_hz, it.sampleMimeType?.substringAfter('/') ?: "?", it.channelCount, it.sampleRate)) }
                engine.audioOutput?.let { add(str(R.string.audio_output, it)) }
                add(str(R.string.bandwidth_kbit_s, engine.bandwidthMeter.bitrateEstimate / 1000))
                add(str(R.string.buffer_s, "%.1f".format(Locale.ROOT, p.totalBufferedDuration / 1000.0)))
                add(str(R.string.dropped_frames_reconnects, engine.droppedFrames, engine.reconnects))
            }
            delay(1_000)
        }
    }
    Column(modifier.background(Scrim, RoundedCornerShape(8.dp)).padding(12.dp)) {
        lines.forEach { Text(it, color = Color.White, style = MaterialTheme.typography.bodySmall) }
    }
}
