package de.iptvplayer.app.player

import androidx.compose.animation.core.tween
import androidx.compose.animation.Crossfade
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import de.iptvplayer.app.isTv
import de.iptvplayer.app.IptvApp
import androidx.compose.runtime.produceState
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import de.iptvplayer.app.R
import de.iptvplayer.app.media.Active
import de.iptvplayer.app.media.MediaNode
import de.iptvplayer.app.media.MediaViewModel
import de.iptvplayer.app.media.QueueItem
import de.iptvplayer.app.media.SmbBackend
import de.iptvplayer.app.media.safeLabel
import de.iptvplayer.app.media.mediaDataSourceFactory
import de.iptvplayer.app.str
import de.iptvplayer.app.ui.AppColors
import de.iptvplayer.app.ui.ChoiceDialog
import de.iptvplayer.app.ui.MediaIcons
import de.iptvplayer.app.ui.themeShape
import de.iptvplayer.core.MediaKind
import de.iptvplayer.core.SmbBrowser
import kotlinx.coroutines.delay
import java.util.Locale

private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 3f)
private const val HIDE_MS = 5000L
private const val SAVE_MS = 10_000L

private class Session(val vm: MediaViewModel) {
    private val browsers = HashMap<String, SmbBrowser>()

    @Synchronized
    fun browserFor(sourceId: String): SmbBrowser? {
        browsers[sourceId]?.let { return it }
        val b = vm.backend(sourceId) as? SmbBackend ?: return null
        return runCatching { b.newStreamBrowser() }.getOrNull()?.also { browsers[sourceId] = it }
    }

    @Synchronized
    fun release() {
        browsers.values.forEach { runCatching { it.destroy() } }
        browsers.clear()
    }
}

private fun subtitleMime(name: String): String? = when (name.substringAfterLast('.', "").lowercase()) {
    "srt" -> MimeTypes.APPLICATION_SUBRIP
    "vtt" -> MimeTypes.TEXT_VTT
    "ass", "ssa" -> MimeTypes.TEXT_SSA
    "ttml", "dfxp" -> MimeTypes.APPLICATION_TTML
    else -> null
}

private fun sidecars(video: String, siblings: List<MediaNode>): List<Pair<MediaNode, String?>> {
    val stem = video.substringBeforeLast('.', video).lowercase()
    return siblings.filter { it.kind == MediaKind.SUBTITLE && subtitleMime(it.name) != null }.mapNotNull { s ->
        val sStem = s.name.substringBeforeLast('.').lowercase()
        when {
            sStem == stem -> s to null
            sStem.startsWith("$stem.") -> s to sStem.removePrefix("$stem.").substringBefore('.').takeIf { it.length in 2..8 }
            else -> null
        }
    }.take(8)
}

private fun buildItem(vm: MediaViewModel, q: QueueItem, siblings: List<MediaNode>): MediaItem? {
    val backend = vm.backend(q.sourceId) ?: return null
    val b = MediaItem.Builder()
        .setUri(backend.uri(q.node))
        .setMediaId(q.key)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(q.node.name.substringBeforeLast('.', q.node.name)).build())
    if (q.node.kind == MediaKind.VIDEO && siblings.isNotEmpty()) {
        val subs = sidecars(q.node.name, siblings).map { (n, lang) ->
            MediaItem.SubtitleConfiguration.Builder(backend.uri(n))
                .setMimeType(subtitleMime(n.name)!!)
                .setLanguage(lang)
                .setLabel(n.name)
                .build()
        }
        b.setSubtitleConfigurations(subs)
    }
    return b.build()
}

private fun fmt(ms: Long): String {
    if (ms < 0) return "--:--"
    val s = ms / 1000
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%02d:%02d".format(m, sec)
}

private fun langName(code: String?): String? = code?.takeIf { it != "und" && it.isNotBlank() }?.let {
    Locale.forLanguageTag(it).getDisplayLanguage(Locale.getDefault()).takeIf { n -> n.isNotBlank() } ?: it
}

private fun channels(n: Int): String? = when (n) {
    1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; in 3..12 -> "$n ch"; else -> null
}

private sealed interface Menu {
    data object None : Menu
    data object Audio : Menu
    data object Subs : Menu
    data object Speed : Menu
    data object Queue : Menu
    data object Save : Menu
}

private class PlayerActions(private val player: Player, private val visible: () -> Boolean, private val onStop: () -> Unit) : MediaActions {
    override fun play() {
        if (visible()) player.play()
    }
    override fun pause() = player.pause()
    override fun next() = player.seekToNextMediaItem()
    override fun previous() = player.seekToPreviousMediaItem()
    override fun stop() = onStop()
}

@OptIn(UnstableApi::class)
@Composable
fun MediaPlayerScreen(vm: MediaViewModel, a: Active.Player) {
    val ctx = LocalContext.current
    val session = remember(a) { Session(vm) }
    val items = remember(a) { a.queue.mapNotNull { q -> buildItem(vm, q, a.siblings)?.let { q to it } } }
    val queue = remember(items) { items.map { it.first } }
    val player = remember(a) {
        val ts = DefaultExtractorsFactory().setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES or DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
            .setTsExtractorMode(TsExtractor.MODE_SINGLE_PMT).setConstantBitrateSeekingEnabled(true)
        ExoPlayer.Builder(ctx, Mp2RenderersFactory(ctx).setEnableDecoderFallback(true))
            .setMediaSourceFactory(DefaultMediaSourceFactory(mediaDataSourceFactory(ctx, session::browserFor), ts))
            .setHandleAudioBecomingNoisy(!ctx.isTv())
            .setAudioAttributes(androidx.media3.common.AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
    }
    var index by remember(a) { mutableIntStateOf(0) }
    var playing by remember(a) { mutableStateOf(false) }
    var buffering by remember(a) { mutableStateOf(true) }
    var position by remember(a) { mutableLongStateOf(0L) }
    var duration by remember(a) { mutableLongStateOf(C.TIME_UNSET) }
    var buffered by remember(a) { mutableLongStateOf(0L) }
    var tracks by remember(a) { mutableStateOf(Tracks.EMPTY) }
    var meta by remember(a) { mutableStateOf(MediaMetadata.EMPTY) }
    var error by remember(a) { mutableStateOf<String?>(null) }
    var speed by remember(a) { mutableStateOf(1f) }
    var repeat by remember(a) { mutableIntStateOf(Player.REPEAT_MODE_OFF) }
    var shuffle by remember(a) { mutableStateOf(false) }
    var resizeIdx by remember(a) { mutableIntStateOf(0) }
    var bars by remember(a) { mutableStateOf(true) }
    var menu by remember(a) { mutableStateOf<Menu>(Menu.None) }
    var resumed by remember(a) { mutableStateOf<Long?>(null) }
    val root = remember { FocusRequester() }
    val playFocus = remember { FocusRequester() }
    var seekStep by remember(a) { mutableLongStateOf(10_000L) }
    var lastSeekAt by remember(a) { mutableLongStateOf(0L) }
    val resizeModes = listOf(AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectRatioFrameLayout.RESIZE_MODE_ZOOM, AspectRatioFrameLayout.RESIZE_MODE_FILL)

    fun current(): QueueItem? = queue.getOrNull(player.currentMediaItemIndex)
    fun persist() {
        val q = current() ?: return
        val d = player.duration
        if (d != C.TIME_UNSET) vm.savePosition(q, player.currentPosition, d)
    }
    fun poke() { bars = true }

    LaunchedEffect(a) {
        if (items.isEmpty()) { vm.close(); return@LaunchedEffect }
        val start = a.index.coerceIn(0, items.lastIndex)
        val pos = vm.resumePosition(items[start].first)
        player.setMediaItems(items.map { it.second }, start, if (pos > 0) pos else C.TIME_UNSET)
        if (pos > 0) resumed = pos
        player.prepare()
        player.playWhenReady = true
    }

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { playing = isPlaying }
            override fun onPlaybackStateChanged(state: Int) { buffering = state == Player.STATE_BUFFERING; if (state == Player.STATE_READY) error = null }
            override fun onTracksChanged(t: Tracks) { tracks = t }
            override fun onMediaMetadataChanged(m: MediaMetadata) { meta = m }
            override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                index = player.currentMediaItemIndex
                error = null
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) resumed = null
            }
            override fun onPlayerError(e: PlaybackException) {
                error = when (e.errorCode) {
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED, PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES, PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> str(R.string.media_format_unsupported)
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND, PlaybackException.ERROR_CODE_IO_NO_PERMISSION -> str(R.string.media_file_unreadable)
                    else -> str(R.string.media_playback_error)
                }
            }
        }
        player.addListener(l)
        onDispose { player.removeListener(l) }
    }
    DisposableEffect(player) {
        onDispose {
            persist()
            player.release()
            session.release()
        }
    }
    val matchRate by produceState(false) {
        value = withContext(Dispatchers.IO) { runCatching { (ctx.applicationContext as IptvApp).playlistStore.playerSettings().matchFrameRate }.getOrDefault(false) }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val mediaSession = remember(player) {
        SystemMediaSession(ctx, PlayerActions(player, { lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }, vm::close))
    }
    DisposableEffect(mediaSession) { onDispose { mediaSession.release() } }
    LaunchedEffect(mediaSession, playing, index) { mediaSession.update(active = true, playing = playing, title = queue.getOrNull(index)?.node?.name) }
    DisposableEffect(lifecycle, player) {
        val o = LifecycleEventObserver { _, ev -> if (ev == Lifecycle.Event.ON_STOP) { persist(); player.pause() } }
        lifecycle.addObserver(o)
        onDispose { lifecycle.removeObserver(o) }
    }
    LaunchedEffect(player) {
        var sinceSave = 0L
        while (true) {
            position = player.currentPosition
            duration = player.duration
            buffered = player.bufferedPosition
            delay(500)
            sinceSave += 500
            if (sinceSave >= SAVE_MS && player.isPlaying) { persist(); sinceSave = 0 }
        }
    }
    LaunchedEffect(bars, playing, menu) {
        if (bars && playing && menu == Menu.None) { delay(HIDE_MS); bars = false }
    }
    LaunchedEffect(Unit) { runCatching { root.requestFocus() } }
    LaunchedEffect(bars) { if (bars) runCatching { playFocus.requestFocus() } else runCatching { root.requestFocus() } }
    LaunchedEffect(resumed) { if (resumed != null) { delay(5000); resumed = null } }
    LaunchedEffect(error) {
        if (error != null && player.hasNextMediaItem()) { delay(2500); if (error != null) player.seekToNextMediaItem() }
    }

    BackHandler {
        when {
            menu != Menu.None -> menu = Menu.None
            bars && playing -> bars = false
            else -> vm.close()
        }
    }

    val hasVideo = tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)
    MatchFrameRate(player, queue.getOrNull(index)?.key.takeIf { hasVideo }, matchRate && ctx.isTv())
    fun seekBy(sign: Int) {
        val now = System.currentTimeMillis()
        seekStep = if (now - lastSeekAt < 700) (seekStep + 10_000).coerceAtMost(120_000) else 10_000
        lastSeekAt = now
        val d = player.duration
        val target = player.currentPosition + sign * seekStep
        player.seekTo(if (d == C.TIME_UNSET) target.coerceAtLeast(0) else target.coerceIn(0, d))
        position = player.currentPosition
    }
    fun togglePlay() { if (player.isPlaying) player.pause() else { if (player.playbackState == Player.STATE_ENDED) player.seekTo(0); player.play() } }

    Box(
        Modifier.fillMaxSize().background(Color.Black).focusRequester(root).focusable()
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val code = ev.nativeKeyEvent.keyCode
                when (code) {
                    android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); poke(); true }
                    android.view.KeyEvent.KEYCODE_MEDIA_PLAY -> { player.play(); true }
                    android.view.KeyEvent.KEYCODE_MEDIA_PAUSE -> { player.pause(); poke(); true }
                    android.view.KeyEvent.KEYCODE_MEDIA_NEXT -> { player.seekToNextMediaItem(); true }
                    android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { player.seekToPreviousMediaItem(); true }
                    android.view.KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekBy(1); true }
                    android.view.KeyEvent.KEYCODE_MEDIA_REWIND -> { seekBy(-1); true }
                    android.view.KeyEvent.KEYCODE_MENU -> { menu = Menu.Queue; true }
                    else -> if (!bars && menu == Menu.None) when (code) {
                        android.view.KeyEvent.KEYCODE_DPAD_LEFT -> { seekBy(-1); true }
                        android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> { seekBy(1); true }
                        android.view.KeyEvent.KEYCODE_DPAD_UP, android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { poke(); true }
                        android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> { togglePlay(); poke(); true }
                        else -> false
                    } else { poke(); false }
                }
            }
            .pointerInput(Unit) { detectTapGestures(onTap = { bars = !bars }, onDoubleTap = { o -> seekBy(if (o.x < size.width / 2) -1 else 1) }) },
    ) {
        val exo = player
        AndroidView(
            factory = { c ->
                PlayerView(c).apply {
                    useController = false
                    isFocusable = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    this.player = exo
                }
            },
            update = { it.resizeMode = resizeModes[resizeIdx % resizeModes.size]; it.keepScreenOn = playing || (buffering && error == null) },
            modifier = Modifier.fillMaxSize(),
        )
        if (queue.getOrNull(index)?.node?.kind == MediaKind.AUDIO || (!hasVideo && tracks.groups.isNotEmpty())) AudioBackdrop(meta, queue.getOrNull(index)?.node?.name.orEmpty())

        if (buffering && error == null) Box(Modifier.align(Alignment.Center)) {
            androidx.compose.material3.CircularProgressIndicator(color = Color.White)
        }
        error?.let {
            Text(
                "⚠ $it", color = Color.White, style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.align(Alignment.Center).clip(themeShape(12)).background(Color.Black.copy(alpha = 0.75f)).padding(16.dp),
            )
        }
        resumed?.let {
            Text(
                str(R.string.media_resumed_at, fmt(it)), color = Color.White, style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 64.dp).clip(themeShape(16)).background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 14.dp, vertical = 6.dp),
            )
        }
        if (bars) {
            Row(
                Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 12.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PlayerButton(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back)) { vm.close() }
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(
                        safeLabel(queue.getOrNull(index)?.node?.name.orEmpty()), color = Color.White, style = MaterialTheme.typography.titleSmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    if (queue.size > 1) Text("${index + 1} / ${queue.size}", color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.bodySmall)
                }
                PlayerButton(MediaIcons.Queue, str(R.string.media_queue)) { menu = Menu.Queue }
                if (tracks.groups.any { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }) PlayerButton(MediaIcons.Audio, str(R.string.media_audio_track)) { menu = Menu.Audio }
                if (hasVideo) PlayerButton(MediaIcons.Subtitles, str(R.string.media_subtitles)) { menu = Menu.Subs }
                PlayerButton(MediaIcons.Speed, str(R.string.media_speed), label = if (speed != 1f) "${speed}x" else null) { menu = Menu.Speed }
                if (hasVideo) PlayerButton(MediaIcons.Photo, str(R.string.media_aspect)) { resizeIdx++ }
                PlayerButton(MediaIcons.Repeat, str(R.string.media_repeat), active = repeat != Player.REPEAT_MODE_OFF, label = if (repeat == Player.REPEAT_MODE_ONE) "1" else null) {
                    repeat = when (repeat) { Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL; Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE; else -> Player.REPEAT_MODE_OFF }
                    player.repeatMode = repeat
                }
                if (queue.size > 1) PlayerButton(MediaIcons.Shuffle, str(R.string.media_shuffle), active = shuffle) { shuffle = !shuffle; player.shuffleModeEnabled = shuffle }
            }
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = 0.6f)).padding(horizontal = 24.dp, vertical = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(fmt(position), color = Color.White, style = MaterialTheme.typography.labelLarge)
                    SeekBar(
                        position, duration, buffered, Modifier.weight(1f).padding(horizontal = 12.dp),
                        onSeek = { p -> player.seekTo(p); position = p },
                        onStep = { seekBy(it) },
                    )
                    Text(if (duration == C.TIME_UNSET) "--:--" else fmt(duration), color = Color.White, style = MaterialTheme.typography.labelLarge)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    PlayerButton(MediaIcons.SkipPrev, str(R.string.media_previous)) { player.seekToPreviousMediaItem() }
                    PlayerButton(MediaIcons.Rewind, str(R.string.media_back_10)) { seekBy(-1) }
                    PlayerButton(if (playing) MediaIcons.Pause else MediaIcons.Play, if (playing) str(R.string.media_pause) else str(R.string.media_play), big = true, modifier = Modifier.focusRequester(playFocus)) { togglePlay() }
                    PlayerButton(MediaIcons.Forward, str(R.string.media_forward_10)) { seekBy(1) }
                    PlayerButton(MediaIcons.SkipNext, str(R.string.media_next)) { player.seekToNextMediaItem() }
                }
            }
        }
    }

    when (menu) {
        Menu.None -> Unit
        Menu.Audio -> {
            val opts = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }.flatMap { g ->
                (0 until g.length).filter { g.isTrackSupported(it) }.map { i ->
                    val f = g.getTrackFormat(i)
                    val label = listOfNotNull(langName(f.language) ?: f.label, channels(f.channelCount), f.sampleMimeType?.substringAfter('/')?.uppercase()).joinToString(" · ")
                    Triple(label.ifEmpty { str(R.string.media_audio_track) } + if (g.isTrackSelected(i)) "  ✓" else "", g, i)
                }
            }
            ChoiceDialog(str(R.string.media_audio_track), opts.map { it.first }, onPick = { k ->
                val (_, g, i) = opts[k]
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)).build()
                menu = Menu.None
            }, onDismiss = { menu = Menu.None })
        }
        Menu.Subs -> {
            val textOff = player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT) || tracks.groups.none { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
            val opts = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }.flatMap { g ->
                (0 until g.length).filter { g.isTrackSupported(it) }.map { i ->
                    val f = g.getTrackFormat(i)
                    val label = langName(f.language) ?: f.label ?: str(R.string.media_subtitles)
                    Triple(label + (f.label?.takeIf { it != label }?.let { " ($it)" } ?: "") + if (g.isTrackSelected(i) && !textOff) "  ✓" else "", g, i)
                }
            }
            ChoiceDialog(str(R.string.media_subtitles), listOf(str(R.string.media_subtitles_off) + if (textOff) "  ✓" else "") + opts.map { it.first }, onPick = { k ->
                val b = player.trackSelectionParameters.buildUpon()
                if (k == 0) b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                else {
                    val (_, g, i) = opts[k - 1]
                    b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false).setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i))
                }
                player.trackSelectionParameters = b.build()
                menu = Menu.None
            }, onDismiss = { menu = Menu.None })
        }
        Menu.Speed -> ChoiceDialog(str(R.string.media_speed), SPEEDS.map { "${it}x" + if (it == speed) "  ✓" else "" }, onPick = {
            speed = SPEEDS[it]
            player.playbackParameters = PlaybackParameters(speed, 1f)
            menu = Menu.None
        }, onDismiss = { menu = Menu.None })
        Menu.Queue -> {
            val rows = queue.mapIndexed { i, q -> (if (i == index) "▶ " else "") + safeLabel(q.node.name) }
            ChoiceDialog(
                str(R.string.media_queue),
                rows + str(R.string.media_playlist_save),
                onPick = { k -> if (k == rows.size) menu = Menu.Save else { player.seekTo(k, 0); menu = Menu.None } },
                onDismiss = { menu = Menu.None },
            )
        }
        Menu.Save -> {
            var name by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { menu = Menu.None },
                title = { Text(str(R.string.media_playlist_save)) },
                text = { OutlinedTextField(name, { name = it.take(80) }, label = { Text(str(R.string.media_playlist_name)) }, singleLine = true) },
                confirmButton = {
                    TextButton(enabled = name.isNotBlank(), onClick = { vm.savePlaylist(name, queue) { ok -> vm.notify(if (ok) str(R.string.media_playlist_saved) else str(R.string.media_error_generic)) }; menu = Menu.None }) {
                        Text(str(R.string.media_save))
                    }
                },
                dismissButton = { TextButton(onClick = { menu = Menu.None }) { Text(str(R.string.cancel)) } },
            )
        }
    }
}

@Composable
private fun AudioBackdrop(meta: MediaMetadata, fallbackTitle: String) {
    val art = remember(meta.artworkData) {
        meta.artworkData?.takeIf { it.size in 1..(6 * 1024 * 1024) }?.let { runCatching { BitmapFactory.decodeByteArray(it, 0, it.size) }.getOrNull() }
    }
    Row(Modifier.fillMaxSize().padding(48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
        Box(Modifier.size(260.dp).clip(themeShape(16)).background(AppColors.surface), contentAlignment = Alignment.Center) {
            if (art != null) Image(art.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(MediaIcons.Music, null, tint = AppColors.textDim, modifier = Modifier.size(96.dp))
        }
        Column(Modifier.padding(start = 32.dp).weight(1f)) {
            Text((meta.title ?: fallbackTitle).toString(), color = Color.White, style = MaterialTheme.typography.headlineSmall, maxLines = 3, overflow = TextOverflow.Ellipsis)
            listOfNotNull(meta.artist, meta.albumTitle).forEach {
                Text(it.toString(), color = Color.White.copy(alpha = 0.75f), style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
private fun PlayerButton(
    icon: ImageVector, description: String, modifier: Modifier = Modifier, big: Boolean = false, active: Boolean = false, label: String? = null, onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        modifier.padding(horizontal = 3.dp).height(if (big) 52.dp else 44.dp).clip(CircleShape)
            .background(if (focused) AppColors.accent else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = if (big) 14.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Crossfade(icon, animationSpec = tween(150), label = "playerIcon") {
            Icon(
                it, description, modifier = Modifier.size(if (big) 30.dp else 24.dp),
                tint = if (focused) AppColors.onAccent else if (active) AppColors.accent else Color.White,
            )
        }
        label?.let { Text(it, color = if (focused) AppColors.onAccent else Color.White, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = 3.dp)) }
    }
}

@Composable
private fun SeekBar(position: Long, duration: Long, buffered: Long, modifier: Modifier, onSeek: (Long) -> Unit, onStep: (Int) -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    var width by remember { mutableIntStateOf(1) }
    val total = if (duration == C.TIME_UNSET || duration <= 0) 0L else duration
    val frac = if (total > 0) (position.toFloat() / total).coerceIn(0f, 1f) else 0f
    val bufFrac = if (total > 0) (buffered.toFloat() / total).coerceIn(0f, 1f) else 0f
    Box(
        modifier.height(32.dp)
            .focusable(interactionSource = interaction)
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.nativeKeyEvent.keyCode) {
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> { onStep(-1); true }
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> { onStep(1); true }
                    else -> false
                }
            }
            .onSizeChanged { width = it.width.coerceAtLeast(1) }
            .pointerInput(total) {
                detectTapGestures { o -> if (total > 0) onSeek((o.x / size.width * total).toLong().coerceIn(0, total)) }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(Modifier.fillMaxWidth().height(if (focused) 8.dp else 4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.25f)))
        Box(Modifier.fillMaxWidth(bufFrac).height(if (focused) 8.dp else 4.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.4f)))
        Box(Modifier.fillMaxWidth(frac).height(if (focused) 8.dp else 4.dp).clip(CircleShape).background(AppColors.accent))
    }
}
