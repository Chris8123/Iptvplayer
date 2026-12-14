package de.iptvplayer.app.ui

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
import de.iptvplayer.core.displayName
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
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

internal const val NO_GROUP = "Ohne Gruppe"
private const val FAV_KEY = FAVORITES_KEY

/** Senderliste für den Player: Favoriten (falls vorhanden), dann sichtbare Gruppen mit durchgehender Nummerierung. */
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
fun AppRoot(vm: MainViewModel, player: PlayerViewModel, vodVm: VodViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val playerUi by player.ui.collectAsStateWithLifecycle()
    val resume by vm.resume.collectAsStateWithLifecycle()
    // Filme/Serien erst nach Senderliste und EPG im Hintergrund prüfen (nicht alles gleichzeitig).
    LaunchedEffect(Unit) { vm.startupRefreshDone.await(); vodVm.checkOnStart() }
    LaunchedEffect(resume, state) {
        val s = state
        val last = resume
        if (last != null && s is UiState.Ready) {
            vm.consumeResume()
            player.resume(buildLineup(s.groups.filter { groupKey(it.name) !in s.hidden }, s.favoritesCount, s.recentCount), last)
        }
    }
    ReminderDialog(vm, player)
    if (playerUi.active) {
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
              // Menü-Taste der Fernbedienung (☰): Einstellungen öffnen/schließen.
              .onPreviewKeyEvent { ev ->
                  if (ev.nativeKeyEvent.keyCode != android.view.KeyEvent.KEYCODE_MENU || state !is UiState.Ready) return@onPreviewKeyEvent false
                  if (ev.type == KeyEventType.KeyDown) vm.settingsOpen.value = !vm.settingsOpen.value
                  true
              },
      ) {
        UpdateDialog(rememberUpdater())
        when (val s = state) {
            UiState.Loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator()
                    Spacer(Modifier.padding(8.dp))
                    Text("Playlist wird geladen …")
                }
            }
            is UiState.Setup -> SourceScreen(s, vm)
            is UiState.Ready -> {
                val section by vodVm.section.collectAsStateWithLifecycle()
                val detail by vodVm.detail.collectAsStateWithLifecycle()
                val settings by vm.settingsOpen.collectAsStateWithLifecycle()
                val openSettings = { vm.settingsOpen.value = true }
                // Tabs stehen in der Kopfzeile des jeweiligen Bereichs (eine Zeile statt zwei).
                val tabs: @Composable () -> Unit = { SectionTabs(section, vodVm::showSection) }
                if (settings) {
                    BackHandler { vm.settingsOpen.value = false }
                    SettingsScreen(s, vm, vodVm, onClose = { vm.settingsOpen.value = false })
                } else when (val kind = section.kind()) {
                    null -> ChannelsScreen(s, vm, player, tabs, openSettings)
                    else -> {
                        BackHandler { vodVm.showSection(Section.LIVE) }
                        VodScreen(kind, vodVm, player, detail, vodVm::showDetail, tabs, openSettings)
                    }
                }
            }
        }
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
    var toast by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(toast) { if (toast != null) { delay(2_500); toast = null } }
    val favToggle = { c: Channel ->
        vm.toggleFavorite(c) { on -> toast = if (on) "★ ${displayName(c.name).name} zu Favoriten hinzugefügt" else "${displayName(c.name).name} aus Favoriten entfernt" }
    }
    LaunchedEffect(Unit) { while (true) { delay(60_000); vm.tickNowNext() } }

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
        val header = rememberHeaderFocus(enabled = wide)
        Column(Modifier.fillMaxSize().padding(horizontal = if (wide) 24.dp else 12.dp, vertical = 4.dp)) {
            // Eine Kopfzeile: Bereichs-Tabs links, TV-Guide und Einstellungen rechts.
            Row(Modifier.fillMaxWidth().height(HEADER_HEIGHT).then(header), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { tabs() }
                if (selectedGroup != null && (wide || phoneChannels)) {
                    HeaderIcon(Icons.Filled.DateRange, "TV-Guide") { showGuide = true }
                }
                HeaderIcon(Icons.Filled.Settings, "Einstellungen", onClick = onSettings)
            }
            if (phoneChannels) {
                // Schmal (Split-Screen): Gruppe als Unterzeile mit Zurück.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") { vm.phoneShowsChannels.value = false }
                    Text(selectedGroup?.let { displayGroup(it).name } ?: NO_GROUP, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (lineup.isEmpty()) {
                Text("Alle Gruppen sind ausgeblendet. In den Einstellungen (Zahnrad) unter „Gruppen ein-/ausblenden“ wieder einblenden.", color = AppColors.textDim)
                return@Column
            }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    GroupList(lineup, selectedGroup, Modifier.width(300.dp).fillMaxHeight().glassPanel()) {
                        vm.selectedGroupKey.value = it.key()
                    }
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f).fillMaxHeight().glassPanel()) {
                        if (selectedGroup?.recent == true) ClearRecentRow(vm::clearRecent)
                        ChannelList(channels, selectedGroup?.firstNumber, playingUrl, nowNext, Modifier.weight(1f).fillMaxWidth(), favToggle, play)
                    }
                }
            } else if (phoneChannels) {
                BackHandler { vm.phoneShowsChannels.value = false }
                Column(Modifier.fillMaxSize()) {
                    if (selectedGroup?.recent == true) ClearRecentRow { vm.clearRecent(); vm.phoneShowsChannels.value = false }
                    ChannelList(channels, selectedGroup?.firstNumber, playingUrl, nowNext, Modifier.weight(1f).fillMaxWidth(), favToggle, play)
                }
            } else {
                GroupList(lineup, selectedGroup, Modifier.fillMaxSize()) {
                    vm.selectedGroupKey.value = it.key()
                    vm.phoneShowsChannels.value = true
                }
            }
        }
        toast?.let {
            Text(it, color = AppColors.text, modifier = Modifier.align(Alignment.BottomCenter).padding(24.dp)
                .background(AppColors.surfaceHigh, RoundedCornerShape(8.dp)).padding(horizontal = 16.dp, vertical = 10.dp))
        }
    }
}

/** Erste Zeile in „Zuletzt gesehen“: Liste leeren. */
@Composable
private fun ClearRecentRow(onClear: () -> Unit) {
    FocusRow(onClick = onClear) {
        Icon(Icons.Filled.Delete, contentDescription = null, tint = AppColors.textDim, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Text("Liste leeren", color = AppColors.textDim)
    }
}

/**
 * Favoriten verwalten: OK/Tippen = auswählen (zum Entfernen), langes OK = Verschiebe-Modus
 * (▲▼ verschieben, OK = ablegen); auf dem Handy ↑/↓-Knöpfe. „Speichern“ übernimmt alles.
 */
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
                // Loslassen gehört dem Zeilen-Handler (setzt das lange OK zurück); nur nach dem Ablegen schlucken.
                if (ev.type != KeyEventType.KeyDown) {
                    if (ok && swallowOkUp) { swallowOkUp = false; return@onPreviewKeyEvent true }
                    return@onPreviewKeyEvent false
                }
                val m = moving ?: return@onPreviewKeyEvent false
                // OK noch gedrückt vom langen Druck: Wiederholungen dürfen den Modus nicht gleich wieder beenden.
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
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück", onClick = onDone)
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text("Favoriten verwalten", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    if (keyboard) "OK = auswählen · langes OK = verschieben (▲▼, OK ablegen)" else "Tippen = auswählen · ↑↓ = verschieben",
                    style = MaterialTheme.typography.bodySmall, color = AppColors.textDim,
                )
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.padding(vertical = 4.dp)) {
            Button(onClick = { vm.saveFavorites(items, selected); onDone() }) {
                Text(if (selected.isEmpty()) "Speichern" else "Speichern, ${selected.size} entfernen")
            }
            if (selected.isNotEmpty()) OutlinedButton(onClick = { selected = emptySet() }) { Text("Auswahl aufheben") }
            else OutlinedButton(onClick = { selected = items.map { it.url }.toSet() }) { Text("Alle auswählen") }
        }
        if (items.isEmpty()) Text("Keine Favoriten", color = AppColors.textDim)
        LazyColumn(Modifier.fillMaxSize()) {
            items(items, key = { it.url }) { c ->
                val dn = remember(c.name) { displayName(c.name) }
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
                        HeaderIcon(Icons.Filled.KeyboardArrowUp, "Nach oben") { move(c.url, -1) }
                        HeaderIcon(Icons.Filled.KeyboardArrowDown, "Nach unten") { move(c.url, +1) }
                    }
                }
            }
        }
    }
}

internal fun formatCount(n: Int) = String.format(Locale.GERMANY, "%,d", n)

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

/** Zeile mit sichtbarem Fokus für die Fire-TV-Fernbedienung (D-Pad). */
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
    val shape = RoundedCornerShape(12.dp)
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
            .clip(shape)
            .background(bg)
            .then(if (focused) Modifier.border(1.5.dp, AppColors.accent.copy(alpha = 0.8f), shape) else Modifier)
            .then(if (onLongClick != null) Modifier.longOkKey(onLongClick) else Modifier)
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick, onLongClick = onLongClick)
            .height(IntrinsicSize.Min),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Akzentbalken links für den aktiven Eintrag.
        Box(Modifier.width(3.dp).fillMaxHeight().background(if (highlighted) AppColors.accent else Color.Transparent))
        Row(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            content()
        }
    }
}


/** Anzeigename über den Rust-Kern (Länderpräfix/Qualität abgetrennt). */
private fun displayGroup(g: LineupGroup): DisplayName =
    if (g.special) DisplayName(g.title, null, emptyList()) else displayName(g.name ?: NO_GROUP)

@Composable
internal fun Chip(text: String, color: Color = AppColors.textDim) {
    Text(
        text, color = color, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, maxLines = 1,
        modifier = Modifier.padding(start = 6.dp).border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(4.dp))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
private fun GroupList(groups: List<LineupGroup>, selected: LineupGroup?, modifier: Modifier, onSelect: (LineupGroup) -> Unit) {
    val listState = rememberLazyListState()
    val selectedIndex = groups.indexOf(selected)
    LaunchedEffect(Unit) { if (selectedIndex > 3) listState.scrollToItem(selectedIndex - 3) }
    LazyColumn(modifier, state = listState) {
        items(groups, key = { it.key() }) { g ->
            val dn = remember(g.name, g.favorites, g.recent) { displayGroup(g) }
            FocusRow(onClick = { onSelect(g) }, highlighted = g == selected) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        dn.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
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
    onFavorite: (Channel) -> Unit,
    onPlay: (Int) -> Unit,
) {
    val now = rememberNow()
    val keyboard = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    // Zuletzt gespielten Sender markieren, hinscrollen und fokussieren (Fernbedienung).
    val playing = remember(channels, playingUrl) { channels.indexOfFirst { it.url == playingUrl } }
    val listState = rememberLazyListState()
    val focus = remember { FocusRequester() }
    val wrap = rememberWrapFocus(listState)
    LaunchedEffect(playing) {
        if (playing < 0) return@LaunchedEffect
        listState.scrollToItem((playing - 3).coerceAtLeast(0))
        // Fokus nur bei Fernbedienung/Tastatur: Auf dem Handy würde das Fokussieren
        // die Liste verschieben (erste Zeile angeschnitten).
        if (!keyboard) return@LaunchedEffect
        withFrameNanos { }
        runCatching { focus.requestFocus() }
    }
    LazyColumn(modifier.then(wrap.list(channels.size)), state = listState) {
        itemsIndexed(channels) { i, c ->
            val active = i == playing
            val dn = remember(c.name) { displayName(c.name) }
            FocusRow(
                onClick = { onPlay(i) },
                onLongClick = { onFavorite(c) },
                highlighted = active,
                modifier = wrap.item(i, channels.size).then(if (active) Modifier.focusRequester(focus) else Modifier),
            ) {
                firstNumber?.let {
                    Text("${it + i}", style = MaterialTheme.typography.labelMedium, maxLines = 1,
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
                if (active) Icon(Icons.Filled.PlayArrow, "Läuft", tint = AppColors.accent, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/** Einheitliche Logo-Kachel: kleine oder dunkle Logos bleiben lesbar. */
@Composable
private fun LogoTile(url: String?, name: String) {
    Box(
        Modifier.size(width = 64.dp, height = 40.dp).clip(RoundedCornerShape(8.dp)).background(AppColors.logoTile).padding(4.dp),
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
    help: String = "Haken = Gruppe wird im Live-TV angezeigt. Auswahl wird gespeichert.",
    noun: String = "Gruppen",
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
            label = { Text("Filter, z. B. DE oder |DE|") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = exitActions,
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).then(exit),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (needle.isEmpty()) {
                OutlinedButton(onClick = { onSetHidden(groups.map { it.name }, false) }) { Text("Alle auswählen") }
                OutlinedButton(onClick = { onSetHidden(groups.map { it.name }, true) }) { Text("Alle abwählen") }
            } else {
                OutlinedButton(onClick = { onSetHidden(matches.map { it.name }, false) }) { Text("${matches.size} Treffer auswählen") }
                OutlinedButton(onClick = { onSetHidden(matches.map { it.name }, true) }) { Text("Treffer abwählen") }
                OutlinedButton(onClick = { filter = "" }) { Text("Filter löschen") }
            }
        }
        Text(
            "${groups.count { groupKey(it.name) !in hidden }} von ${groups.size} $noun ausgewählt",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(vertical = 4.dp),
        )
        LazyColumn(Modifier.fillMaxSize()) {
            items(matches, key = { groupKey(it.name) }) { g ->
                val visible = groupKey(g.name) !in hidden
                FocusRow(onClick = { onSetHidden(listOf(g.name), visible) }) {
                    Checkbox(checked = visible, onCheckedChange = null)
                    Spacer(Modifier.width(8.dp))
                    Text(g.name ?: NO_GROUP, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("${g.channelCount}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

/** EPG-Statuszeile: antippen klappt die vollständige Meldung bzw. Quelle und Hinweis auf. */
@Composable
private fun EpgStatus(epg: MainViewModel.EpgUi, onReload: () -> Unit, vm: MainViewModel, headModifier: Modifier = Modifier) {
    // Bei einem Fehler gleich aufgeklappt, damit „EPG-Quelle wählen“ sichtbar ist.
    var open by rememberSaveable(epg.error != null) { mutableStateOf(epg.error != null) }
    var userOpened by remember { mutableStateOf(false) }
    var chooseSource by rememberSaveable { mutableStateOf(false) }
    val small = MaterialTheme.typography.labelSmall
    val summary = epg.summary
    val (line, detail, color) = when {
        epg.loading -> Triple("Programmführer wird geladen … (kann einige Minuten dauern)", null, AppColors.accent)
        epg.error != null -> Triple("⚠ Programmführer nicht geladen – unten „EPG-Quelle wählen“ (Vorschlag: epgshare01 DE)", epg.error, AppColors.warning)
        summary != null && summary.programmes > 0uL -> Triple(
            "EPG: ${formatCount(summary.programmes.toInt())} Sendungen · ${summary.channels} Sender · ${summary.source}",
            summary.note, AppColors.textDim,
        )
        else -> Triple("Kein Programmführer – antippen", null, AppColors.textDim)
    }
    // Kopfzeile und Aktionen sind getrennte Fokus-Ziele: Eine fokussierte Karte als
    // Ganzes würde die Knöpfe darin für die Fernbedienung unerreichbar machen.
    val headInteraction = remember { MutableInteractionSource() }
    val headFocused by headInteraction.collectIsFocusedAsState()
    val firstAction = remember { FocusRequester() }
    val shape = RoundedCornerShape(8.dp)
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
                SmallAction("Erneut laden", Modifier.focusRequester(firstAction)) { open = false; onReload() }
                SmallAction("EPG-Quelle wählen …") { chooseSource = true }
            }
            // Fernbedienung: nach dem Aufklappen durch OK gleich auf die erste Aktion.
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
    val shape = RoundedCornerShape(6.dp)
    Text(text, style = MaterialTheme.typography.labelMedium, color = if (focused) AppColors.text else AppColors.accent, fontWeight = FontWeight.SemiBold,
        modifier = modifier.clip(shape)
            .background(if (focused) AppColors.accent.copy(alpha = 0.35f) else Color.Transparent)
            .then(if (focused) Modifier.border(1.5.dp, AppColors.accent, shape) else Modifier)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(vertical = 6.dp, horizontal = 8.dp))
}

/** Auswahl: nur Anbieter, öffentliche Quelle (Vorschlag) oder eigene XMLTV-URL. */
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
        title = { Text("EPG-Quelle") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Zuerst wird immer der Programmführer deines Anbieters versucht. Liefert der nichts, wird diese Quelle genutzt. " +
                    "Sender werden über die EPG-ID oder den Namen zugeordnet.", style = MaterialTheme.typography.bodySmall)
                SourceOption("Nur Anbieter", "keine zusätzliche Quelle", current == null) { save(null) }
                presets.forEach { p -> SourceOption(p.name, p.info, current == p.url) { save(p.url) } }
                Text("Öffentliche Quellen nennen keine Lizenz: nur privat nutzen.", style = MaterialTheme.typography.labelSmall, color = AppColors.textDim)
                OutlinedTextField(custom, { custom = it; error = null }, label = { Text("Eigene XMLTV-URL (.xml / .xml.gz)") },
                    singleLine = true, modifier = Modifier.fillMaxWidth().then(exit),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (custom.isNotBlank()) save(custom) }))
                error?.let { Text(it, color = AppColors.warning, style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = { if (custom.isNotBlank()) save(custom) }, enabled = custom.isNotBlank()) { Text("URL übernehmen") } },
        dismissButton = { TextButton(onClick = { onDone(false) }) { Text("Abbrechen") } },
    )
}

@Composable
private fun SourceOption(title: String, info: String, selected: Boolean, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (focused) AppColors.surfaceHigh else if (selected) AppColors.accent.copy(alpha = 0.18f) else Color.Transparent)
            .then(if (focused) Modifier.border(1.5.dp, AppColors.accent, shape) else Modifier)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick).padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Nur die Zeile ist Fokus-Ziel (sonst zwei Stopps pro Eintrag).
        RadioButton(selected = selected, onClick = null)
        Column(Modifier.padding(start = 4.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(info, style = MaterialTheme.typography.labelSmall, color = AppColors.textDim)
        }
    }
}

/**
 * Einstellungen: alles, was die Playlist steuert (Aktualisieren, Playlist ändern,
 * Gruppen, Favoriten, Programmführer, Filme/Serien, Hinweise). Der Hauptbildschirm
 * zeigt nur noch Tabs, Guide/Suche und das Zahnrad.
 */
@Composable
internal fun SettingsScreen(state: UiState.Ready, vm: MainViewModel, vodVm: VodViewModel, onClose: () -> Unit) {
    // Hauptmenü ("") → Untermenü (playlist, live, epg, vod, app) → Seite (groups, favorites, …).
    var page by rememberSaveable { mutableStateOf("") }
    // Zurück auf den Eintrag, über den das Untermenü geöffnet wurde (Fernbedienung).
    var lastMain by rememberSaveable { mutableStateOf("playlist") }
    when (page) {
        "groups" -> {
            BackHandler { page = "live" }
            Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") { page = "live" }
                    Text("Gruppen ein-/ausblenden", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f).padding(start = 4.dp))
                    HeaderIcon(Icons.Filled.Check, "Fertig", tint = AppColors.accent) { page = "live" }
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
        "grouporder" -> {
            BackHandler { page = "live" }
            GroupOrderPage(state, vm, onDone = { page = "live" })
            return
        }
        "ha" -> {
            HaSettingsPage(onDone = { page = "" })
            return
        }
        "licenses" -> {
            LicensesPage(onDone = { page = "app" })
            return
        }
        "design" -> {
            DesignPage(onDone = { page = "app" })
            return
        }
        "game" -> {
            AntennaPage(onDone = { page = "app" })
            return
        }
    }
    val epg by vm.epg.collectAsStateWithLifecycle()
    val vodImport by vodVm.import.collectAsStateWithLifecycle()
    val updater = rememberUpdater()
    val first = remember(page) { FocusRequester() }
    LaunchedEffect(page) { runCatching { first.requestFocus() } }
    // Seite einer einzelnen Playlist ("pl:<id>") liegt unter „Playlist“.
    val parent = if (page.startsWith("pl:")) "playlist" else ""
    if (page != "") BackHandler { page = parent }
    val playlists by vm.playlists.collectAsStateWithLifecycle()
    val activeId by vm.activePlaylistId.collectAsStateWithLifecycle()
    val openPlaylist = playlists.firstOrNull { "pl:${it.id}" == page }
    val vodLine = vodImport.summary?.let { "${formatCount(it.movies.toInt())} Filme · ${formatCount(it.series.toInt())} Serien" }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(Modifier.heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") { if (page == "") onClose() else page = parent }
            Text(
                "Einstellungen" + when (page) {
                    "playlist" -> " › Playlist"
                    "live" -> " › Live-TV"
                    "epg" -> " › Programmführer"
                    "vod" -> " › Filme & Serien"
                    "app" -> " › App"
                    else -> openPlaylist?.let { " › Playlist › ${it.name}" } ?: ""
                },
                style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp),
            )
        }
        Column(Modifier.fillMaxSize().glassPanel().verticalScroll(rememberScrollState())) {
            when (page) {
                "" -> {
                    // Ein Eintrag je Bereich; die Zeile darunter zeigt den aktuellen Stand.
                    fun open(p: String) { lastMain = p; page = p }
                    @Composable
                    fun mainEntry(key: String, title: String, subtitle: String) =
                        SettingsEntry(title, subtitle, if (key == lastMain) Modifier.focusRequester(first) else Modifier) { open(key) }
                    mainEntry("playlist", "Playlist", (playlists.firstOrNull { it.id == activeId }?.name?.plus(" · ") ?: "") +
                        "${formatCount(state.summary.liveChannels.toInt())} Sender · ${playlists.size} Playlist" + (if (playlists.size == 1) "" else "s"))
                    mainEntry("live", "Live-TV", "Gruppen, Favoriten, Start mit letztem Sender")
                    mainEntry("epg", "Programmführer (EPG)", epg.summary?.takeIf { it.programmes > 0uL }?.let { "${formatCount(it.programmes.toInt())} Sendungen · ${it.source}" }
                        ?: if (epg.error != null) "⚠ nicht geladen" else "Quelle wählen, neu laden")
                    mainEntry("vod", "Filme & Serien", vodLine ?: "Neu laden")
                    mainEntry("ha", "Smart Home", "Home Assistant (MQTT) · " + haSummary())
                    mainEntry("app", "App", "Update, Lizenzen, Über · Version ${updater.currentVersion}")
                }
                "playlist" -> {
                    SettingsEntry(
                        "Aktualisieren",
                        "${formatCount(state.summary.liveChannels.toInt())} Sender · ${state.groups.size} Gruppen – Liste und Programmführer neu laden",
                        Modifier.focusRequester(first),
                    ) { vm.refresh(); onClose() }
                    state.warnings.forEach { Text("⚠ $it", color = AppColors.warning, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp)) }
                    // Alle Playlists: OK öffnet Wechseln, Quelle ändern, Umbenennen, Löschen.
                    playlists.forEach { p ->
                        val active = p.id == activeId
                        SettingsEntry((if (active) "✓ " else "") + p.name, p.kind.label() + if (active) " · aktiv" else " · OK = wechseln, bearbeiten") { page = "pl:${p.id}" }
                    }
                    SettingsEntry("＋ Playlist hinzufügen", "M3U-Adresse, M3U-Datei oder Xtream Codes") { vm.openSourceForm(null) }
                }
                "live" -> {
                    SettingsEntry("Gruppen ein-/ausblenden", "${state.groups.size - state.hidden.size} von ${state.groups.size} sichtbar", Modifier.focusRequester(first)) { page = "groups" }
                    SettingsEntry("Reihenfolge der Gruppen", "Gruppen verschieben, die Sendernummern folgen der Reihenfolge") { page = "grouporder" }
                    SettingsEntry(
                        "Favoriten verwalten",
                        if (state.favoritesCount > 0) "${state.favoritesCount} Favoriten sortieren oder entfernen" else "Noch keine – langes OK auf einem Sender",
                    ) { if (state.favoritesCount > 0) page = "favorites" }
                    val resumeLast by vm.resumeLastChannel.collectAsStateWithLifecycle()
                    SettingsEntry(
                        "Beim Start letzten Sender abspielen",
                        if (resumeLast) "An – die App startet mit dem zuletzt gesehenen Sender" else "Aus – die App startet in der Senderliste",
                    ) { vm.toggleResumeLastChannel() }
                }
                "epg" -> EpgStatus(epg, onReload = { vm.loadEpg() }, vm = vm, headModifier = Modifier.focusRequester(first))
                "vod" -> SettingsEntry(
                    "Filme und Serien neu laden",
                    when {
                        vodImport.loading -> "Wird geladen … (kann einige Minuten dauern)"
                        vodImport.error != null -> "⚠ ${vodImport.error}"
                        vodLine != null -> vodLine + (vodImport.summary?.note?.let { " · ⚠ $it" } ?: "")
                        else -> "Noch nicht geladen"
                    },
                    Modifier.focusRequester(first),
                ) { vodVm.refresh() }
                "app" -> {
                    SettingsEntry("App-Update", updateSummary(updater), Modifier.focusRequester(first)) { onUpdateEntry(updater) }
                    SettingsEntry("Design", "${AppColors.variant.label} · ${ThemeVariant.entries.size} Varianten, Glas-Optik") { page = "design" }
                    SettingsEntry("Open-Source-Lizenzen", "© 2026 Chris8123 · enthaltene Bibliotheken und ihre Lizenzen") { page = "licenses" }
                    // Geheimmenü: 7× OK (bzw. Tippen) auf „Über“ startet das Easter Egg.
                    var aboutTaps by remember { mutableIntStateOf(0) }
                    SettingsEntry("Über IPTV Player", "Version ${updater.currentVersion} · Design by C. Strunk") {
                        if (++aboutTaps >= 7) { aboutTaps = 0; page = "game" }
                    }
                }
                else -> if (openPlaylist != null) PlaylistPage(openPlaylist, openPlaylist.id == activeId, vm, Modifier.focusRequester(first)) { page = "playlist" }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

/** Eine Playlist: wechseln, Quelle ändern, umbenennen, löschen (Löschen mit Bestätigung). */
@Composable
private fun PlaylistPage(p: PlaylistEntry, active: Boolean, vm: MainViewModel, modifier: Modifier, onDone: () -> Unit) {
    var renaming by rememberSaveable(p.id) { mutableStateOf(false) }
    var name by rememberSaveable(p.id) { mutableStateOf(p.name) }
    var confirmDelete by remember(p.id) { mutableStateOf(false) }
    if (active) SettingsEntry("Aktive Playlist", p.kind.label(), modifier) { onDone() }
    else SettingsEntry("Diese Playlist verwenden", "Wechselt die Senderliste (Daten der anderen bleiben gespeichert)", modifier) { vm.switchPlaylist(p.id) }
    SettingsEntry("Quelle ändern", "Adresse, Datei oder Xtream-Zugang") { vm.openSourceForm(p) }
    SettingsEntry("Umbenennen", p.name) { renaming = !renaming }
    if (renaming) {
        val (exit, exitActions) = rememberTextFieldExit()
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(name, { name = it.take(60) }, singleLine = true, label = { Text("Name") },
                keyboardActions = exitActions, modifier = Modifier.weight(1f).then(exit))
            Spacer(Modifier.width(8.dp))
            Button(onClick = { vm.renamePlaylist(p, name); renaming = false }) { Text("Speichern") }
        }
    }
    SettingsEntry(
        if (confirmDelete) "Wirklich löschen? Nochmal OK" else "Löschen",
        if (active) "Senderliste, EPG, Favoriten und Zugangsdaten dieser Playlist werden entfernt; danach wird die nächste aktiv"
        else "Senderliste, EPG, Favoriten und Zugangsdaten dieser Playlist werden entfernt",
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

/**
 * Fernbedienung: ▼ auf dem letzten Eintrag springt zum ersten, ▲ auf dem ersten zum letzten.
 * Nur bei einem neuen Tastendruck (gehaltene Taste bleibt am Ende stehen).
 * `list` kommt an die LazyColumn, `item(i)` an jeden Eintrag.
 */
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

/**
 * Textfeld auf dem Fire TV verlassen: ▼/▲ springen zum nächsten Element darunter/darüber,
 * statt die Bildschirmtastatur erneut zu öffnen. „Fertig“/„Suchen“ auf der Tastatur
 * schließt sie und springt nach unten (z. B. in die Suchergebnisse).
 */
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

/** Feste Höhe der Kopfzeile in allen Bereichen (sonst springt sie beim Tab-Wechsel). */
internal val HEADER_HEIGHT = 48.dp

/**
 * Fernbedienung: Zurück aus einer Liste springt in die Kopfzeile (Tabs, Menü),
 * statt ganz nach oben scrollen zu müssen. Ist die Kopfzeile schon fokussiert,
 * gilt das normale Zurück. Rückgabe = Modifier für die Kopfzeile.
 */
@Composable
internal fun rememberHeaderFocus(enabled: Boolean): Modifier {
    val requester = remember { FocusRequester() }
    var inHeader by remember { mutableStateOf(false) }
    // Nur mit Fernbedienung/Tastatur: Im Touch-Modus (Handy) kann die Kopfzeile keinen
    // Fokus bekommen, dann schluckte dieser Handler jedes Zurück und die App ließ sich
    // nicht mehr beenden.
    val keys = LocalInputModeManager.current.inputMode == InputMode.Keyboard
    BackHandler(enabled = enabled && keys && !inHeader) { runCatching { requester.requestFocus() } }
    return Modifier.onFocusChanged { inHeader = it.hasFocus }.focusRequester(requester)
}
