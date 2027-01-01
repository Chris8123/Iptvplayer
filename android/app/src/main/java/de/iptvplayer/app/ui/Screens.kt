package de.iptvplayer.app.ui

import de.iptvplayer.core.plainGroup
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.HorizontalDivider
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.basicMarquee
import androidx.compose.runtime.key
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.runtime.snapshotFlow
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Close
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import de.iptvplayer.app.Lang
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import de.iptvplayer.app.player.longOkKey
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import de.iptvplayer.core.epgPresets
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.core.Channel
import de.iptvplayer.core.PlaylistEntry
import de.iptvplayer.core.Group
import de.iptvplayer.app.player.LineupGroup
import de.iptvplayer.app.player.PlayerScreen
import de.iptvplayer.app.player.PlayerViewModel
import de.iptvplayer.app.player.title
import de.iptvplayer.core.DisplayName
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import java.util.Locale
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalInputModeManager
import de.iptvplayer.core.NowNext
import kotlinx.coroutines.delay

internal val NO_GROUP: String get() = str(R.string.no_group)
private const val FAV_KEY = FAVORITES_KEY
private const val PIN_IDLE_RELOCK_MS = 30 * 60_000L

fun buildLineup(visible: List<Group>, favoritesCount: Int, recentCount: Int): List<LineupGroup> = buildList {
    if (favoritesCount > 0) add(LineupGroup(null, favoritesCount, favorites = true, firstNumber = null))
    if (recentCount > 0) add(LineupGroup(null, recentCount, favorites = false, firstNumber = null, recent = true))
    var next = 1
    for (g in visible) {
        val n = g.channelCount.toInt()
        add(LineupGroup(g.name, n, favorites = false, firstNumber = next))
        next += n
    }
}

private fun LineupGroup.key() = if (favorites) FAV_KEY else if (recent) RECENT_KEY else groupKey(name)

@Composable
fun AppRoot(vm: MainViewModel, player: PlayerViewModel, vodVm: VodViewModel, mediaVm: de.iptvplayer.app.media.MediaViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val playerActive by remember(player) { player.ui.map { it.active }.distinctUntilChanged() }.collectAsStateWithLifecycle(player.ui.value.active)
    val resume by vm.resume.collectAsStateWithLifecycle()

    LaunchedEffect(Unit) { vm.startupRefreshDone.await(); vodVm.checkOnStart() }
    LaunchedEffect(resume, state) {
        val s = state
        val last = resume
        if (last != null && s is UiState.Ready) {
            vm.consumeResume()
            player.resume(buildLineup(s.groups.filter { groupKey(it.name) !in s.hidden }, s.favoritesCount, s.recentCount), last)
        }
    }
    val pip by player.pictureInPicture.collectAsStateWithLifecycle()
    if (!pip) ReminderDialog(vm, player)
    val mediaActive by mediaVm.active.collectAsStateWithLifecycle()
    LaunchedEffect(playerActive) { if (playerActive && mediaVm.active.value != null) mediaVm.close() }
    val pinOpen by vm.pinIsUnlocked.collectAsStateWithLifecycle()
    var pinWasOpen by remember { mutableStateOf(false) }
    LaunchedEffect(pinOpen) {
        if (pinWasOpen && !pinOpen) vodVm.onPinLocked()
        pinWasOpen = pinOpen
    }
    when (val m = mediaActive) {
        is de.iptvplayer.app.media.Active.Viewer -> { ImageViewerScreen(mediaVm, m); return }
        is de.iptvplayer.app.media.Active.Player -> { de.iptvplayer.app.player.MediaPlayerScreen(mediaVm, m); return }
        null -> Unit
    }
    val view = androidx.compose.ui.platform.LocalView.current
    var lastInput by remember { androidx.compose.runtime.mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    var saver by remember { mutableStateOf(false) }
    var keepAwake by remember { mutableStateOf(false) }
    val overview = !playerActive && mediaActive == null && state is UiState.Ready
    LaunchedEffect(playerActive, mediaActive) { lastInput = android.os.SystemClock.elapsedRealtime(); saver = false }
    LaunchedEffect(overview) {
        if (!overview) { saver = false; keepAwake = false; return@LaunchedEffect }
        while (true) {
            val idle = android.os.SystemClock.elapsedRealtime() - lastInput
            saver = idle >= SCREENSAVER_IDLE_MS
            keepAwake = idle < SCREENSAVER_KEEP_AWAKE_MS
            if (idle >= PIN_IDLE_RELOCK_MS && vm.pinIsSet.value && vm.pinIsUnlocked.value) vm.lockPin()
            kotlinx.coroutines.delay(2_000)
        }
    }
    DisposableEffect(keepAwake) {
        view.keepScreenOn = keepAwake
        onDispose { view.keepScreenOn = false }
    }
    if (playerActive) {
        PlayerScreen(player)
        DisposableEffect(Unit) {
            onDispose {
                player.lastClosed?.let { (g, url) -> vm.rememberPlaying(g.key(), url) }
                vm.refreshFavorites()
                vodVm.afterPlayback()
            }
        }
        return
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
      Box(Modifier.fillMaxSize().themeBackdrop())
      Box(
          Modifier.fillMaxSize().safeDrawingPadding()

              .pointerInput(Unit) {
                  awaitPointerEventScope {
                      while (true) {
                          val e = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                          lastInput = android.os.SystemClock.elapsedRealtime()
                          if (saver) {
                              e.changes.forEach { it.consume() }
                              if (e.type == androidx.compose.ui.input.pointer.PointerEventType.Press) saver = false
                          }
                      }
                  }
              }
              .onPreviewKeyEvent { ev ->
                  lastInput = android.os.SystemClock.elapsedRealtime()
                  if (saver) {
                      if (ev.type == KeyEventType.KeyDown) saver = false
                      return@onPreviewKeyEvent true
                  }
                  if (ev.nativeKeyEvent.keyCode != android.view.KeyEvent.KEYCODE_MENU || state !is UiState.Ready) return@onPreviewKeyEvent false
                  if (ev.type == KeyEventType.KeyDown) vm.settingsOpen.value = !vm.settingsOpen.value
                  true
              },
      ) {
        when (val s = state) {
            UiState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.padding(8.dp))
                    Text(str(R.string.loading_playlist))
                }
            }
            is UiState.Setup -> SourceScreen(s, vm)
            is UiState.Ready -> {
                val section by vodVm.section.collectAsStateWithLifecycle()
                val detail by vodVm.detail.collectAsStateWithLifecycle()
                val settings by vm.settingsOpen.collectAsStateWithLifecycle()
                val openSettings = { vm.settingsOpen.value = true }

                val tabs: @Composable () -> Unit = { SectionTabs(section, vodVm::showSection) }
                if (settings) {
                    BackHandler { vm.settingsOpen.value = false }
                    SettingsScreen(s, vm, vodVm, onClose = { vm.settingsOpen.value = false })
                } else if (section == Section.MEDIA) {
                    MediaSection(mediaVm, tabs, openSettings, onLeave = { vodVm.showSection(Section.LIVE) })
                } else when (val kind = section.kind()) {
                    null -> ChannelsScreen(s, vm, player, tabs, openSettings)
                    else -> {
                        BackHandler { vodVm.showSection(Section.LIVE) }
                        VodScreen(kind, vodVm, player, detail, vodVm::showDetail, tabs, openSettings)
                    }
                }
            }
        }
        if (saver && overview) ScreenSaver()
      }
    }
}

@Composable
private fun ChannelsScreen(
    state: UiState.Ready,
    vm: MainViewModel,
    player: PlayerViewModel,
    tabs: @Composable () -> Unit,
    onSettings: () -> Unit,
) {
    val groups = state.groups
    val visibleGroups = remember(groups, state.hidden) { groups.filter { groupKey(it.name) !in state.hidden } }
    val lineup = remember(visibleGroups, state.favoritesCount, state.recentCount) { buildLineup(visibleGroups, state.favoritesCount, state.recentCount) }
    val selected by vm.selectedGroupKey.collectAsStateWithLifecycle()
    val playingUrl by vm.playingUrl.collectAsStateWithLifecycle()
    val selectedIndex = lineup.indexOfFirst { it.key() == selected }.let { if (it < 0) 0 else it }
    val selectedGroup = lineup.getOrNull(selectedIndex)
    val channels by vm.channels.collectAsStateWithLifecycle()
    LaunchedEffect(selectedGroup) { if (selectedGroup != null) vm.selectGroup(selectedGroup.name, selectedGroup.favorites, selectedGroup.recent) }
    val play = { i: Int -> player.start(lineup, selectedIndex, i) }
    val showChannelsOnPhone by vm.phoneShowsChannels.collectAsStateWithLifecycle()
    val nowNext by vm.nowNext.collectAsStateWithLifecycle()
    var showGuide by rememberSaveable { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var toast by remember { mutableStateOf<String?>(null) }
    var toastSuccess by remember { mutableStateOf(false) }
    LaunchedEffect(toast) { if (toast != null) { delay(2_500); toast = null } }
    val notice by vm.notice.collectAsStateWithLifecycle()
    LaunchedEffect(notice) { if (notice != null) { delay(8_000); vm.clearNotice() } }
    val favToggle = { c: Channel ->
        vm.toggleFavorite(c) { on -> toastSuccess = on; toast = if (on) str(R.string.added_to_favourites_2, cachedDisplayName(c.name).name) else str(R.string.removed_from_favourites_2, cachedDisplayName(c.name).name) }
    }
    LaunchedEffect(Unit) { while (true) { delay(60_000); vm.tickNowNext() } }
    val pinSet by vm.pinIsSet.collectAsStateWithLifecycle()
    val pinUnlocked by vm.pinIsUnlocked.collectAsStateWithLifecycle()
    var pinPrompt by remember { mutableStateOf(false) }
    val playlists by vm.playlists.collectAsStateWithLifecycle()
    var choosePlaylist by remember { mutableStateOf(false) }

    if (showGuide && selectedGroup != null) {
        BackHandler { showGuide = false }
        GuideScreen(
            title = displayGroup(selectedGroup).name,
            channels = channels,
            firstNumber = selectedGroup.firstNumber,
            startIndex = channels.indexOfFirst { it.url == playingUrl }.coerceAtLeast(0),
            load = vm::programmes,
            onPlay = { showGuide = false; play(it) },
            onClose = { showGuide = false },
            loadArchive = player::archiveDays,
            onCatchup = { c, p -> showGuide = false; player.startCatchup(c, p) },
        )
        return
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val phoneChannels = !wide && showChannelsOnPhone
        val header = rememberHeaderFocus(enabled = wide && !searching)
        Column(Modifier.fillMaxSize().padding(horizontal = if (wide) 24.dp else 12.dp, vertical = 4.dp)) {
            Row(Modifier.fillMaxWidth().height(HEADER_HEIGHT).then(header), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { tabs() }
                if (playlists.size > 1) HeaderIcon(Icons.AutoMirrored.Filled.List, str(R.string.switch_playlist)) { choosePlaylist = true }
                HeaderIcon(if (searching) Icons.Filled.Close else Icons.Filled.Search, str(R.string.search)) { searching = !searching }
                if (!searching && selectedGroup != null && (wide || phoneChannels)) {
                    HeaderIcon(Icons.Filled.DateRange, str(R.string.tv_guide)) { showGuide = true }
                }
                if (pinSet) {
                    HeaderIcon(
                        Icons.Filled.Lock,
                        str(if (pinUnlocked) R.string.pin_lock_icon_unlocked else R.string.pin_lock_icon_locked),
                        tint = if (pinUnlocked) AppColors.accent else AppColors.text,
                    ) { if (pinUnlocked) vm.lockPin() else pinPrompt = true }
                }
                HeaderIcon(Icons.Filled.Settings, str(R.string.settings), onClick = onSettings)
            }
            if (pinPrompt) {
                PinDialog(str(R.string.pin_unlock_action), listOf(str(R.string.pin_field)), { v -> pinError(vm.unlockPin(v[0])) }) { pinPrompt = false }
            }
            if (choosePlaylist) PlaylistDialog(vm) { choosePlaylist = false }
            if (searching) {
                BackHandler { searching = false }
                ChannelSearch(vm) { player.startChannel(lineup, it) }
                return@Column
            }
            if (phoneChannels) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back)) { vm.phoneShowsChannels.value = false }
                    Text(selectedGroup?.let { displayGroup(it).name } ?: NO_GROUP, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (lineup.isEmpty()) {
                Text(str(R.string.all_groups_are_hidden_show), color = AppColors.textDim)
                return@Column
            }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    GroupList(lineup, selectedGroup, Modifier.width(300.dp).fillMaxHeight()) {
                        vm.selectedGroupKey.value = it.key()
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        if (selectedGroup?.recent == true) ClearRecentRow(vm::clearRecent)
                        ChannelList(channels, selectedGroup?.firstNumber, playingUrl, nowNext, Modifier.weight(1f).fillMaxWidth(), vm::showRows, favToggle, play)
                    }
                }
            } else if (phoneChannels) {
                BackHandler { vm.phoneShowsChannels.value = false }
                Column(Modifier.fillMaxSize()) {
                    if (selectedGroup?.recent == true) ClearRecentRow { vm.clearRecent(); vm.phoneShowsChannels.value = false }
                    ChannelList(channels, selectedGroup?.firstNumber, playingUrl, nowNext, Modifier.weight(1f).fillMaxWidth(), vm::showRows, favToggle, play)
                }
            } else {
                GroupList(lineup, selectedGroup, Modifier.fillMaxSize()) {
                    vm.selectedGroupKey.value = it.key()
                    vm.phoneShowsChannels.value = true
                }
            }
        }
        (toast ?: notice)?.let {
            key(it) {
                Text(it, color = AppColors.text, modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp)
                    .successPulse(toastSuccess && it == toast)
                    .background(AppColors.surfaceHigh, themeShape(8)).padding(horizontal = 16.dp, vertical = 10.dp))
            }
        }
    }
}

@Composable
private fun ClearRecentRow(onClear: () -> Unit) {
    FocusRow(onClick = onClear) {
        Icon(Icons.Filled.Delete, contentDescription = null, tint = AppColors.textDim, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text(str(R.string.clear_list), color = AppColors.textDim)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FavoritesEditor(vm: MainViewModel, onDone: () -> Unit) {
    var list by remember { mutableStateOf<List<Channel>?>(null) }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var moving by remember { mutableStateOf<String?>(null) }
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    LaunchedEffect(Unit) { list = vm.favoritesList() }
    val items = list ?: return
    fun move(url: String, delta: Int) {
        val i = items.indexOfFirst { it.url == url }
        val j = i + delta
        if (i < 0 || j !in items.indices) return
        list = items.toMutableList().also { val c = it.removeAt(i); it.add(j, c) }
    }
    var swallowOkUp by remember { mutableStateOf(false) }
    Column(
        Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp)
            .onPreviewKeyEvent { ev ->
                val code = ev.nativeKeyEvent.keyCode
                val ok = code == android.view.KeyEvent.KEYCODE_DPAD_CENTER || code == android.view.KeyEvent.KEYCODE_ENTER

                if (ev.type != KeyEventType.KeyDown) {
                    if (ok && swallowOkUp) { swallowOkUp = false; return@onPreviewKeyEvent true }
                    return@onPreviewKeyEvent false
                }
                val m = moving ?: return@onPreviewKeyEvent false

                if (ok && ev.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent true
                when (code) {
                    android.view.KeyEvent.KEYCODE_DPAD_UP -> { move(m, -1); true }
                    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> { move(m, +1); true }
                    android.view.KeyEvent.KEYCODE_DPAD_CENTER, android.view.KeyEvent.KEYCODE_ENTER -> { moving = null; swallowOkUp = true; true }
                    android.view.KeyEvent.KEYCODE_BACK -> { moving = null; true }
                    else -> true
                }
            },
    ) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back), onClick = onDone)
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text(str(R.string.manage_favourites), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    if (keyboard) str(R.string.ok_select_long_ok_move) else str(R.string.tap_select_move),
                    style = MaterialTheme.typography.bodySmall, color = AppColors.textDim,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            Button(onClick = { vm.saveFavorites(items, selected); onDone() }) {
                Text(if (selected.isEmpty()) str(R.string.save) else str(R.string.save_remove, selected.size))
            }
            if (selected.isNotEmpty()) OutlinedButton(onClick = { selected = emptySet() }) { Text(str(R.string.clear_selection)) }
            else OutlinedButton(onClick = { selected = items.map { it.url }.toSet() }) { Text(str(R.string.select_all)) }
        }
        if (items.isEmpty()) Text(str(R.string.no_favourites), color = AppColors.textDim)
        LazyColumn(Modifier.fillMaxSize()) {
            items(items, key = { it.url }) { c ->
                val dn = remember(c.name) { cachedDisplayName(c.name) }
                val isMoving = moving == c.url
                FocusRow(
                    onClick = { selected = if (c.url in selected) selected - c.url else selected + c.url },
                    onLongClick = { moving = c.url },
                    highlighted = isMoving,
                ) {
                    Checkbox(checked = c.url in selected, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    LogoTile(c.logo, dn.name)
                    Spacer(Modifier.width(12.dp))
                    Text(dn.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = if (isMoving) AppColors.accent else AppColors.text)
                    if (isMoving) Text("▲▼", color = AppColors.accent)
                    if (!keyboard) {
                        HeaderIcon(Icons.Filled.KeyboardArrowUp, str(R.string.up)) { move(c.url, -1) }
                        HeaderIcon(Icons.Filled.KeyboardArrowDown, str(R.string.down)) { move(c.url, +1) }
                    }
                }
            }
        }
    }
}

internal fun formatCount(n: Int) = String.format(Lang.locale(), "%,d", n)

@Composable
internal fun HeaderIcon(icon: ImageVector, description: String, tint: Color = AppColors.text, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box(
        Modifier.size(44.dp).clip(CircleShape)
            .background(if (focused) AppColors.accent.copy(alpha = 0.35f) else Color.Transparent)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = description, tint = tint.copy(alpha = 0.85f), modifier = Modifier.size(22.dp))
    }
}

@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FocusRow(
    onClick: () -> Unit,
    highlighted: Boolean = false,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    content: @Composable RowScope.() -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = themeShape(12)
    val bg by animateColorAsState(
        when {
            focused -> AppColors.surfaceHigh
            highlighted -> AppColors.accent.copy(alpha = 0.10f)
            else -> Color.Transparent
        },
        label = "rowBg",
    )
    val scale by animateFloatAsState(if (focused) 1.015f else 1f, label = "rowScale")
    Row(
        modifier
            .fillMaxWidth()
            .padding(vertical = 1.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .pressScale(interaction)
            .clip(shape)
            .background(bg)
            .then(if (focused) Modifier.border(1.5.dp, AppColors.accent.copy(alpha = 0.8f), shape) else Modifier)
            .then(if (onLongClick != null) Modifier.longOkKey(onLongClick) else Modifier)
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick, onLongClick = onLongClick)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(3.dp).fillMaxHeight().background(if (highlighted) AppColors.accent else Color.Transparent))
        Row(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            CompositionLocalProvider(LocalRowFocused provides focused) { content() }
        }
    }
}

private val LocalRowFocused = compositionLocalOf { false }

@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun RowText(text: String, modifier: Modifier = Modifier, color: Color = Color.Unspecified, fontWeight: FontWeight? = null) {
    val scroll = if (LocalRowFocused.current) Modifier.basicMarquee(iterations = 1, initialDelayMillis = 800) else Modifier
    Text(text, modifier.then(scroll), color = color, fontWeight = fontWeight, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun PlaylistHeading(name: String) {
    Row(Modifier.fillMaxWidth().padding(start = 13.dp, top = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.labelLarge, color = AppColors.accent,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        HorizontalDivider(Modifier.weight(1f).padding(start = 10.dp), color = AppColors.textDim.copy(alpha = 0.3f))
    }
}

private fun playlistOf(group: String?): String? = group?.let { cachedDisplayName(it).playlist }

internal fun <T> playlistHeadings(list: List<T>, group: (T) -> String?): List<String?> {
    var last: String? = null
    return list.map { e -> playlistOf(group(e)).let { p -> p.takeIf { it != last }.also { last = p } } }
}

internal fun <T> LazyListScope.itemsByPlaylist(list: List<T>, headings: List<String?>, key: (T) -> String, row: @Composable (T) -> Unit) {
    list.forEachIndexed { i, e ->
        headings[i]?.let { name -> item(key = "playlist|" + key(e)) { PlaylistHeading(name) } }
        item(key = key(e)) { row(e) }
    }
}

private fun displayGroup(g: LineupGroup): DisplayName =
    if (g.special) DisplayName(g.title, null, emptyList(), null) else cachedDisplayName(g.name ?: NO_GROUP)

@Composable
internal fun Chip(text: String, color: Color = AppColors.textDim) {
    Text(
        text, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, maxLines = 1,
        modifier = Modifier.padding(start = 6.dp).border(1.dp, color.copy(alpha = 0.5f), themeShape(4))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
private fun GroupList(groups: List<LineupGroup>, selected: LineupGroup?, modifier: Modifier, onSelect: (LineupGroup) -> Unit) {
    val listState = rememberLazyListState()
    val selectedIndex = groups.indexOf(selected)
    val headings = remember(groups) { playlistHeadings(groups) { it.name } }
    LaunchedEffect(Unit) { if (selectedIndex > 3) listState.scrollToItem(selectedIndex - 3 + headings.take(selectedIndex - 2).count { it != null }) }
    LazyColumn(modifier, state = listState) {
        itemsByPlaylist(groups, headings, { it.key() }) { g ->
            val dn = remember(g.name, g.favorites, g.recent) { displayGroup(g) }
            FocusRow(onClick = { onSelect(g) }, highlighted = g == selected) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    RowText(
                        dn.name, Modifier.weight(1f, fill = false),
                        color = if (g == selected) AppColors.accent else AppColors.text,
                        fontWeight = if (g == selected) FontWeight.SemiBold else FontWeight.Normal,
                    )
                    dn.country?.let { Chip(it) }
                    dn.tags.forEach { Chip(it) }
                }
                Spacer(Modifier.width(8.dp))
                Text("${g.count}", style = MaterialTheme.typography.labelMedium, color = AppColors.textDim)
            }
        }
    }
}

@Composable
private fun ChannelList(
    channels: List<Channel>,
    firstNumber: Int?,
    playingUrl: String?,
    nowNext: Map<String, NowNext>,
    modifier: Modifier,
    onVisible: (Int, Int) -> Unit,
    onFavorite: (Channel) -> Unit,
    onPlay: (Int) -> Unit,
) {
    val now = rememberNow()
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard

    val playing = remember(channels, playingUrl) { channels.indexOfFirst { it.url == playingUrl } }
    val listState = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val wrap = rememberWrapFocus(listState)
    LaunchedEffect(playing) {
        if (playing < 0) return@LaunchedEffect
        listState.scrollToItem((playing - 3).coerceAtLeast(0))

        if (!keyboard) return@LaunchedEffect
        withFrameNanos { }
        runCatching { focus.requestFocus() }
    }
    LaunchedEffect(listState, channels) {
        snapshotFlow { listState.firstVisibleItemIndex to listState.layoutInfo.visibleItemsInfo.size }.distinctUntilChanged().collectLatest { (first, count) ->
            delay(100)
            onVisible(first, first + count)
        }
    }
    LazyColumn(modifier.then(wrap.list(channels.size)), state = listState) {
        itemsIndexed(channels) { i, c ->
            val active = i == playing
            val dn = remember(c.name) { cachedDisplayName(c.name) }
            FocusRow(
                onClick = { onPlay(i) },
                onLongClick = { onFavorite(c) },
                highlighted = active,
                modifier = wrap.item(i, channels.size).then(if (active) Modifier.focusRequester(focus) else Modifier),
            ) {
                (c.number?.toInt() ?: firstNumber?.plus(i))?.let {
                    Text("$it", style = MaterialTheme.typography.labelMedium, maxLines = 1,
                        color = if (active) AppColors.accent else AppColors.textDim, modifier = Modifier.width(44.dp))
                }
                LogoTile(c.logo, dn.name)
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            dn.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyLarge,
                            color = if (active) AppColors.accent else AppColors.text,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                        )
                        dn.tags.forEach { Chip(it, if (it == "4K" || it == "UHD" || it == "8K") AppColors.accent else AppColors.textDim) }
                    }
                    c.tvgId?.let { nowNext[it.lowercase()] }?.let { NowLine(it.current, it.next, now) }
                }
                if (active) Icon(Icons.Filled.PlayArrow, str(R.string.playing), tint = AppColors.accent, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
internal fun LogoTile(url: String?, name: String) {
    Box(
        Modifier.size(width = 64.dp, height = 40.dp).clip(themeShape(8)).background(AppColors.logoTile).padding(4.dp),
        contentAlignment = Alignment.Center,
    ) {
        ChannelLogo(url, name, 32.dp, Modifier.fillMaxSize())
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GroupEditor(
    groups: List<Group>,
    hidden: Set<String>,
    onSetHidden: (List<String?>, Boolean) -> Unit,
    help: String = str(R.string.tick_group_is_shown_in),
    noun: String = str(R.string.groups),
) {
    var filter by rememberSaveable { mutableStateOf("") }
    val needle = filter.trim()
    val matches = remember(groups, needle) {
        if (needle.isEmpty()) groups else groups.filter { (it.name ?: NO_GROUP).contains(needle, ignoreCase = true) }
    }
    val (exit, exitActions) = rememberTextFieldExit()
    Column {
        Text(help, style = MaterialTheme.typography.bodySmall)
        OutlinedTextField(
            value = filter,
            onValueChange = { filter = it },
            label = { Text(str(R.string.filter_e_g_de_or)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = exitActions,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).then(exit),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (needle.isEmpty()) {
                OutlinedButton(onClick = { onSetHidden(groups.map { it.name }, false) }) { Text(str(R.string.select_all)) }
                OutlinedButton(onClick = { onSetHidden(groups.map { it.name }, true) }) { Text(str(R.string.deselect_all)) }
            } else {
                OutlinedButton(onClick = { onSetHidden(matches.map { it.name }, false) }) { Text(str(R.string.select_matches, matches.size)) }
                OutlinedButton(onClick = { onSetHidden(matches.map { it.name }, true) }) { Text(str(R.string.deselect_matches)) }
                OutlinedButton(onClick = { filter = "" }) { Text(str(R.string.clear_filter)) }
            }
        }
        Text(
            str(R.string.of_selected, groups.count { groupKey(it.name) !in hidden }, groups.size, noun),
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        val headings = remember(matches) { playlistHeadings(matches) { it.name } }
        LazyColumn(Modifier.fillMaxSize()) {
            itemsByPlaylist(matches, headings, { groupKey(it.name) }) { g ->
                val visible = groupKey(g.name) !in hidden
                FocusRow(onClick = { onSetHidden(listOf(g.name), visible) }) {
                    Checkbox(checked = visible, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    RowText(remember(g.name) { g.name?.let(::plainGroup) ?: NO_GROUP }, Modifier.weight(1f))
                    Text("${g.channelCount}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun EpgStatus(epg: MainViewModel.EpgUi, onReload: () -> Unit, vm: MainViewModel, headModifier: Modifier = Modifier) {
    var open by rememberSaveable(epg.error != null) { mutableStateOf(epg.error != null) }
    var userOpened by remember { mutableStateOf(false) }
    var chooseSource by rememberSaveable { mutableStateOf(false) }
    val small = MaterialTheme.typography.labelSmall
    val summary = epg.summary
    val (line, detail, color) = when {
        epg.loading -> Triple(str(R.string.loading_programme_guide_may_take), null, AppColors.accent)
        epg.error != null -> Triple(str(R.string.programme_guide_not_loaded_choose), epg.error, AppColors.warning)
        summary != null && summary.programmes > 0uL -> Triple(
            str(R.string.epg_programmes_channels, formatCount(summary.programmes.toInt()), summary.channels, summary.source),
            summary.note, AppColors.textDim,
        )
        else -> Triple(str(R.string.no_programme_guide_tap), null, AppColors.textDim)
    }

    val headInteraction = remember { MutableInteractionSource() }
    val headFocused by headInteraction.collectIsFocusedAsState()
    val firstAction = remember { FocusRequester() }
    val shape = themeShape(8)
    Column(
        Modifier.fillMaxWidth().padding(bottom = 6.dp).clip(shape)
            .background(if (open) AppColors.surface else Color.Transparent),
    ) {
        Text(
            line, style = small, color = color, maxLines = if (open) 3 else 1, overflow = TextOverflow.Ellipsis,
            modifier = headModifier.fillMaxWidth().clip(shape)
                .background(if (headFocused) AppColors.surfaceHigh else Color.Transparent)
                .then(if (headFocused) Modifier.border(1.5.dp, AppColors.accent.copy(alpha = 0.8f), shape) else Modifier)
                .clickable(interactionSource = headInteraction, indication = null, enabled = !epg.loading) { open = !open; userOpened = open }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        )
        if (open) {
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = AppColors.text, modifier = Modifier.padding(horizontal = 8.dp))
            Row(Modifier.padding(start = 6.dp, top = 4.dp, bottom = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                SmallAction(str(R.string.reload), Modifier.focusRequester(firstAction)) { open = false; onReload() }
                SmallAction(str(R.string.select_epg_source)) { chooseSource = true }
            }

            if (userOpened) LaunchedEffect(Unit) { runCatching { firstAction.requestFocus() } }
        }
    }
    if (chooseSource) {
        EpgSourceDialog(vm, onDone = { changed -> chooseSource = false; if (changed) { open = false; onReload() } })
    }
}

@Composable
private fun SmallAction(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = themeShape(6)
    Text(text, style = MaterialTheme.typography.labelMedium, color = if (focused) AppColors.text else AppColors.accent, fontWeight = FontWeight.SemiBold,
        modifier = modifier.clip(shape)
            .background(if (focused) AppColors.accent.copy(alpha = 0.35f) else Color.Transparent)
            .then(if (focused) Modifier.border(1.5.dp, AppColors.accent, shape) else Modifier)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 8.dp))
}

@Composable
private fun EpgSourceDialog(vm: MainViewModel, onDone: (changed: Boolean) -> Unit) {
    val presets = remember { epgPresets() }
    var current by remember { mutableStateOf<String?>(null) }
    var custom by rememberSaveable { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        current = vm.epgSourceUrl()
        if (current != null && presets.none { it.url == current }) custom = current.orEmpty()
    }
    val save = { url: String? -> vm.setEpgSource(url) { err -> if (err == null) onDone(true) else error = err } }
    val (exit, _) = rememberTextFieldExit()
    AlertDialog(
        onDismissRequest = { onDone(false) },
        title = { Text(str(R.string.epg_source)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(str(R.string.your_provider_s_programme_guide), style = MaterialTheme.typography.bodySmall)
                SourceOption(str(R.string.provider_only), str(R.string.no_additional_source), current == null) { save(null) }
                presets.forEach { p -> SourceOption(p.name, p.info, current == p.url) { save(p.url) } }
                Text(str(R.string.public_sources_state_no_licence), style = MaterialTheme.typography.labelSmall, color = AppColors.textDim)
                OutlinedTextField(custom, { custom = it; error = null }, label = { Text(str(R.string.custom_xmltv_url_xml_xml)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth().then(exit),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (custom.isNotBlank()) save(custom) }))
                error?.let { Text(it, color = AppColors.warning, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { if (custom.isNotBlank()) save(custom) }, enabled = custom.isNotBlank()) { Text(str(R.string.use_url)) } },
        dismissButton = { TextButton(onClick = { onDone(false) }) { Text(str(R.string.cancel)) } },
    )
}

@Composable
private fun PlaylistDialog(vm: MainViewModel, onDone: () -> Unit) {
    val playlists by vm.playlists.collectAsStateWithLifecycle()
    val activeId by vm.activePlaylistId.collectAsStateWithLifecycle()
    val showsAll by vm.showsAll.collectAsStateWithLifecycle()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { withFrameNanos { }; runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDone,
        title = { Text(str(R.string.switch_playlist)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SourceOption(str(R.string.all_playlists), str(R.string.all_playlists_hint), showsAll, if (showsAll) Modifier.focusRequester(focus) else Modifier) {
                    onDone()
                    if (!showsAll) vm.showAllPlaylists(true)
                }
                playlists.forEach { p ->
                    val active = !showsAll && p.id == activeId
                    SourceOption(p.name, p.kind.label(), active, if (active) Modifier.focusRequester(focus) else Modifier) {
                        onDone()
                        if (!active) vm.switchPlaylist(p.id)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDone) { Text(str(R.string.cancel)) } },
    )
}

@Composable
private fun SourceOption(title: String, info: String, selected: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = themeShape(8)
    Row(
        modifier.fillMaxWidth().clip(shape)
            .background(if (focused) AppColors.surfaceHigh else if (selected) AppColors.accent.copy(alpha = 0.18f) else Color.Transparent)
            .then(if (focused) Modifier.border(1.5.dp, AppColors.accent, shape) else Modifier)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(info, style = MaterialTheme.typography.labelSmall, color = AppColors.textDim)
        }
    }
}

@Composable
internal fun SettingsScreen(state: UiState.Ready, vm: MainViewModel, vodVm: VodViewModel, onClose: () -> Unit) {
    var page by rememberSaveable { mutableStateOf("") }

    var lastMain by rememberSaveable { mutableStateOf("playlist") }
    when (page) {
        "groups" -> {
            BackHandler { page = "live" }
            Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back)) { page = "live" }
                    Text(str(R.string.show_hide_groups), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f).padding(start = 4.dp))
                    HeaderIcon(Icons.Filled.Check, str(R.string.done), tint = AppColors.accent) { page = "live" }
                }
                GroupEditor(state.groups, state.hidden, vm::setGroupsHidden)
            }
            return
        }
        "favorites" -> {
            BackHandler { page = "live" }
            FavoritesEditor(vm, onDone = { page = "live" })
            return
        }
        "pin" -> {
            PinPage(state, vm, onDone = { page = "" })
            return
        }
        "grouporder" -> {
            BackHandler { page = "live" }
            GroupOrderPage(state, vm, onDone = { page = "live" })
            return
        }
        "ha" -> {
            HaSettingsPage(onDone = { page = "" })
            return
        }
        "backup" -> {
            BackupPage(restoreOnly = false, onDone = { page = "" }, onRestored = { vm.restart.value = true })
            return
        }
        "language" -> {
            LanguagePage(onDone = { page = "app" })
            return
        }
        "licenses" -> {
            LicensesPage(onDone = { page = "app" })
            return
        }
        "crash" -> {
            CrashLogPage(onDone = { page = "app" })
            return
        }
        "design" -> {
            DesignPage(onDone = { page = "app" })
            return
        }
        "game" -> {
            CatRunPage(onDone = { page = "app" })
            return
        }
    }
    val epg by vm.epg.collectAsStateWithLifecycle()
    val vodImport by vodVm.import.collectAsStateWithLifecycle()
    val updater = rememberUpdater()
    val first = remember(page) { FocusRequester() }
    LaunchedEffect(page) { runCatching { first.requestFocus() } }

    val parent = if (page.startsWith("pl:")) "playlist" else ""
    if (page != "") BackHandler { page = parent }
    val playlists by vm.playlists.collectAsStateWithLifecycle()
    val activeId by vm.activePlaylistId.collectAsStateWithLifecycle()
    val showsAll by vm.showsAll.collectAsStateWithLifecycle()
    val openPlaylist = playlists.firstOrNull { "pl:${it.id}" == page }
    val vodLine = vodImport.summary?.let { str(R.string.movies_and_series_count, formatCount(it.movies.toInt()), formatCount(it.series.toInt())) }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back)) { if (page == "") onClose() else page = parent }
            Text(
                str(R.string.settings) + when (page) {
                    "playlist" -> str(R.string.playlist)
                    "live" -> str(R.string.live_tv)
                    "epg" -> str(R.string.programme_guide)
                    "vod" -> str(R.string.movies_series)
                    "app" -> str(R.string.app)
                    else -> openPlaylist?.let { str(R.string.playlist_2, it.name) } ?: ""
                },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp),
            )
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            when (page) {
                "" -> {
                    fun open(p: String) { lastMain = p; page = p }
                    @Composable
                    fun mainEntry(key: String, title: String, subtitle: String) =
                        SettingsEntry(title, subtitle, if (key == lastMain) Modifier.focusRequester(first) else Modifier) { open(key) }
                    mainEntry("playlist", str(R.string.playlist_3), ((if (showsAll) str(R.string.all_playlists) else playlists.firstOrNull { it.id == activeId }?.name)?.plus(" · ") ?: "") +
                        str(R.string.channels_and_playlists, formatCount(state.summary.liveChannels.toInt()), playlists.size))
                    mainEntry("live", str(R.string.live_tv_2), str(R.string.groups_favourites_start_with_last_channel))
                    mainEntry("pin", str(R.string.pin_title), pinSummary(vm))
                    mainEntry("epg", str(R.string.programme_guide_epg), epg.summary?.takeIf { it.programmes > 0uL }?.let { str(R.string.programmes, formatCount(it.programmes.toInt()), it.source) }
                        ?: if (epg.error != null) str(R.string.not_loaded) else str(R.string.choose_source_reload))
                    mainEntry("vod", str(R.string.movies_series_2), vodLine ?: str(R.string.reload_2))
                    mainEntry("ha", str(R.string.smart_home), str(R.string.ha_summary, haSummary()))
                    mainEntry("backup", str(R.string.backup_title), str(R.string.backup_menu_summary))
                    mainEntry("app", "App", str(R.string.update_licences_about_version, updater.currentVersion))
                }
                "playlist" -> {
                    SettingsEntry(
                        str(R.string.refresh),
                        str(R.string.channels_groups_reload_list_and, formatCount(state.summary.liveChannels.toInt()), state.groups.size),
                        Modifier.focusRequester(first),
                    ) { vm.refresh(); onClose() }
                    state.warnings.forEach { Text("⚠ $it", color = AppColors.warning, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) }

                    if (playlists.size > 1) {
                        SettingsEntry(str(R.string.show_all_playlists), str(if (showsAll) R.string.show_all_on else R.string.show_all_off)) { vm.showAllPlaylists(!showsAll) }
                    }
                    playlists.forEach { p ->
                        val active = !showsAll && p.id == activeId
                        SettingsEntry((if (active) "✓ " else "") + p.name, p.kind.label() + if (active) str(R.string.active) else str(R.string.ok_switch_edit)) { page = "pl:${p.id}" }
                    }
                    SettingsEntry(str(R.string.add_playlist_2), str(R.string.m3u_url_m3u_file_or)) { vm.openSourceForm(null) }
                }
                "live" -> {
                    SettingsEntry(str(R.string.show_hide_groups), str(R.string.of_visible, state.groups.size - state.hidden.size, state.groups.size), Modifier.focusRequester(first)) { page = "groups" }
                    SettingsEntry(str(R.string.group_order), str(R.string.move_groups_channel_numbers_follow)) { page = "grouporder" }
                    SettingsEntry(
                        str(R.string.manage_favourites),
                        if (state.favoritesCount > 0) str(R.string.sort_or_remove_favourites, state.favoritesCount) else str(R.string.none_yet_long_ok_on),
                    ) { if (state.favoritesCount > 0) page = "favorites" }
                    val resumeLast by vm.resumeLastChannel.collectAsStateWithLifecycle()
                    SettingsEntry(
                        str(R.string.play_last_channel_on_start),
                        if (resumeLast) str(R.string.on_the_app_starts_with) else str(R.string.off_the_app_starts_in),
                    ) { vm.toggleResumeLastChannel() }
                    if (playlists.size > 1) {
                        val standby by vm.standby.collectAsStateWithLifecycle()
                        SettingsEntry(str(R.string.standby_channel), str(if (!standby) R.string.standby_off else if (showsAll) R.string.standby_on else R.string.standby_needs_all)) { vm.toggleStandby() }
                    }
                }
                "epg" -> EpgStatus(epg, onReload = { vm.loadEpg() }, vm = vm, headModifier = Modifier.focusRequester(first))
                "vod" -> SettingsEntry(
                    str(R.string.reload_movies_and_series),
                    when {
                        vodImport.loading -> str(R.string.loading_may_take_a_few, str(R.string.movies_and_series))
                        vodImport.error != null -> "⚠ ${vodImport.error}"
                        vodLine != null -> vodLine + (vodImport.summary?.note?.let { " · ⚠ $it" } ?: "")
                        else -> str(R.string.not_loaded_yet)
                    },
                    Modifier.focusRequester(first),
                ) { vodVm.refresh() }
                "app" -> {
                    SettingsEntry(str(R.string.app_update), updateSummary(updater), Modifier.focusRequester(first)) { onUpdateEntry(updater) }
                    SettingsEntry(str(R.string.design), str(R.string.designs, AppColors.variant.label, ThemeVariant.entries.size)) { page = "design" }
                    SettingsEntry(str(R.string.language), str(R.string.language_hint, Lang.choice.displayName())) { page = "language" }
                    SettingsEntry(str(R.string.crash_log), str(R.string.crash_log_hint)) { page = "crash" }
                    SettingsEntry(str(R.string.open_source_licences), str(R.string.n_2026_chris8123_included_libraries_and)) { page = "licenses" }

                    var aboutTaps by remember { mutableIntStateOf(0) }
                    SettingsEntry(str(R.string.about_iptv_player), str(R.string.version_n, updater.currentVersion)) {
                        if (++aboutTaps >= 7) { aboutTaps = 0; page = "game" }
                    }
                }
                else -> if (openPlaylist != null) PlaylistPage(openPlaylist, !showsAll && openPlaylist.id == activeId, vm, Modifier.focusRequester(first)) { page = "playlist" }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun PlaylistPage(p: PlaylistEntry, active: Boolean, vm: MainViewModel, modifier: Modifier, onDone: () -> Unit) {
    var renaming by rememberSaveable(p.id) { mutableStateOf(false) }
    var name by rememberSaveable(p.id) { mutableStateOf(p.name) }
    var confirmDelete by remember(p.id) { mutableStateOf(false) }
    if (active) SettingsEntry(str(R.string.active_playlist), p.kind.label(), modifier) { onDone() }
    else SettingsEntry(str(R.string.use_this_playlist), str(R.string.switches_the_channel_list_the), modifier) { vm.switchPlaylist(p.id) }
    SettingsEntry(str(R.string.change_source_2), str(R.string.url_file_or_xtream_login)) { vm.openSourceForm(p) }
    SettingsEntry(str(R.string.rename), p.name) { renaming = !renaming }
    if (renaming) {
        val (exit, exitActions) = rememberTextFieldExit()
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(name, { name = it.take(60) }, singleLine = true, label = { Text(str(R.string.name)) },
                keyboardActions = exitActions, modifier = Modifier.weight(1f).then(exit))
            Spacer(Modifier.width(8.dp))
            Button(onClick = { vm.renamePlaylist(p, name); renaming = false }) { Text(str(R.string.save)) }
        }
    }
    SettingsEntry(
        if (confirmDelete) str(R.string.really_delete_press_ok_again) else str(R.string.delete),
        if (active) str(R.string.channel_list_epg_favourites_and)
        else str(R.string.channel_list_epg_favourites_and_2),
    ) {
        if (confirmDelete) { vm.deletePlaylist(p.id); onDone() } else confirmDelete = true
    }
}

@Composable
internal fun SettingsEntry(title: String, subtitle: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FocusRow(onClick = onClick, modifier = modifier) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

internal class WrapFocus(private val state: LazyListState, private val scope: kotlinx.coroutines.CoroutineScope) {
    private val first = FocusRequester()
    private val last = FocusRequester()
    private var focused by mutableIntStateOf(-1)

    fun item(i: Int, count: Int): Modifier = Modifier
        .onFocusChanged { if (it.hasFocus) focused = i else if (focused == i) focused = -1 }
        .then(if (i == 0) Modifier.focusRequester(first) else Modifier)
        .then(if (i == count - 1) Modifier.focusRequester(last) else Modifier)

    fun list(count: Int): Modifier = Modifier.onPreviewKeyEvent { ev ->
        if (ev.type != KeyEventType.KeyDown || count < 2 || ev.nativeKeyEvent.repeatCount > 0) return@onPreviewKeyEvent false
        val (index, target) = when {
            ev.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_DOWN && focused == count - 1 -> 0 to first
            ev.nativeKeyEvent.keyCode == android.view.KeyEvent.KEYCODE_DPAD_UP && focused == 0 -> count - 1 to last
            else -> return@onPreviewKeyEvent false
        }
        scope.launch {
            state.scrollToItem(index)
            withFrameNanos { }
            runCatching { target.requestFocus() }
        }
        true
    }
}

@Composable
internal fun rememberWrapFocus(state: LazyListState): WrapFocus {
    val scope = rememberCoroutineScope()
    return remember(state) { WrapFocus(state, scope) }
}

@Composable
internal fun rememberTextFieldExit(): Pair<Modifier, KeyboardActions> {
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val keyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current
    val down = { keyboard?.hide(); focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Down) }
    val modifier = Modifier.onPreviewKeyEvent { ev ->
        val dir = when (ev.nativeKeyEvent.keyCode) {
            android.view.KeyEvent.KEYCODE_DPAD_DOWN -> androidx.compose.ui.focus.FocusDirection.Down
            android.view.KeyEvent.KEYCODE_DPAD_UP -> androidx.compose.ui.focus.FocusDirection.Up
            else -> return@onPreviewKeyEvent false
        }
        if (ev.type == KeyEventType.KeyDown) { keyboard?.hide(); focusManager.moveFocus(dir) }
        true
    }
    return modifier to KeyboardActions(onDone = { down() }, onSearch = { down() }, onGo = { down() })
}

internal val HEADER_HEIGHT = 48.dp

@Composable
internal fun rememberHeaderFocus(enabled: Boolean): Modifier {
    val requester = remember { FocusRequester() }
    var inHeader by remember { mutableStateOf(false) }

    val keys = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    BackHandler(enabled = enabled && keys && !inHeader) { runCatching { requester.requestFocus() } }
    return Modifier.onFocusChanged { inHeader = it.hasFocus }.focusRequester(requester)
}
