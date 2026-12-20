package de.iptvplayer.app.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Build
import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.R
import de.iptvplayer.app.media.DeviceBackend
import de.iptvplayer.app.media.MediaBackend
import de.iptvplayer.app.media.MediaNode
import de.iptvplayer.app.media.MediaSourceDef
import de.iptvplayer.app.media.MediaThumbs
import de.iptvplayer.app.media.MediaViewModel
import de.iptvplayer.app.media.SourceType
import de.iptvplayer.app.media.safeLabel
import de.iptvplayer.app.str
import de.iptvplayer.core.MediaKind
import de.iptvplayer.core.MediaRef
import de.iptvplayer.core.MediaSort
import de.iptvplayer.core.SmbTarget
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

private sealed interface MediaPage {
    data object Home : MediaPage
    data object AddChoice : MediaPage
    data object SmbForm : MediaPage
}

@Composable
fun MediaSection(vm: MediaViewModel, tabs: @Composable () -> Unit, onSettings: () -> Unit, onLeave: () -> Unit) {
    val browser by vm.browser.collectAsStateWithLifecycle()
    var page by remember { mutableStateOf<MediaPage>(MediaPage.Home) }
    val notice by vm.notice.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { vm.refreshHome() }

    BackHandler {
        when {
            page != MediaPage.Home -> page = MediaPage.Home
            browser.sourceId != null -> vm.up()
            else -> onLeave()
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth().height(HEADER_HEIGHT), verticalAlignment = Alignment.CenterVertically) {
            val inBrowser = browser.sourceId != null && page == MediaPage.Home
            if (inBrowser || page != MediaPage.Home) {
                HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, str(R.string.back)) { if (page != MediaPage.Home) page = MediaPage.Home else vm.up() }
                Text(
                    when (page) {
                        MediaPage.AddChoice -> str(R.string.media_add_source)
                        MediaPage.SmbForm -> str(R.string.media_smb_title)
                        else -> browser.crumbs.joinToString(" › ") { safeLabel(it.label) }
                    },
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(start = 4.dp),
                )
            } else {
                Box(Modifier.weight(1f)) { tabs() }
            }
            if (inBrowser) BrowserActions(vm)
            if (page == MediaPage.Home && !inBrowser) {
                HeaderIcon(Icons.Filled.Add, str(R.string.media_add_source)) { page = MediaPage.AddChoice }
                HeaderIcon(Icons.Filled.Settings, str(R.string.settings), onClick = onSettings)
            }
        }
        notice?.let {
            Text(it, color = AppColors.warning, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 4.dp))
        }
        when {
            page == MediaPage.AddChoice -> AddSourcePage(vm, onSmb = { page = MediaPage.SmbForm }, onDone = { page = MediaPage.Home })
            page == MediaPage.SmbForm -> SmbSourceForm(vm, onDone = { page = MediaPage.Home })
            browser.sourceId != null -> BrowserPane(vm)
            else -> HomePane(vm, onAdd = { page = MediaPage.AddChoice })
        }
    }
}

@Composable
private fun BrowserActions(vm: MediaViewModel) {
    val st by vm.browser.collectAsStateWithLifecycle()
    var sortOpen by remember { mutableStateOf(false) }
    val hasMedia = st.entries.any { it.kind == MediaKind.VIDEO || it.kind == MediaKind.AUDIO }
    val hasImages = st.entries.any { it.kind == MediaKind.IMAGE }
    if (hasMedia) HeaderIcon(MediaIcons.Play, str(R.string.media_play_all)) { vm.playAllHere() }
    if (hasImages) HeaderIcon(MediaIcons.Slideshow, str(R.string.media_slideshow)) { vm.slideshowHere() }
    HeaderIcon(MediaIcons.Sort, str(R.string.media_sort)) { sortOpen = true }
    HeaderIcon(if (st.grid) MediaIcons.Rows else MediaIcons.Grid, if (st.grid) str(R.string.media_view_list) else str(R.string.media_view_grid)) { vm.toggleGrid() }
    HeaderIcon(Icons.Filled.Refresh, str(R.string.media_refresh)) { vm.reload() }
    if (sortOpen) {
        val modes = MediaSort.entries
        ChoiceDialog(str(R.string.media_sort), modes.map { sortLabel(it) }, onPick = { vm.setSort(modes[it]); sortOpen = false }, onDismiss = { sortOpen = false })
    }
}

private fun sortLabel(s: MediaSort): String = str(
    when (s) {
        MediaSort.NAME_ASC -> R.string.media_sort_name
        MediaSort.NAME_DESC -> R.string.media_sort_name_desc
        MediaSort.DATE_NEW -> R.string.media_sort_date_new
        MediaSort.DATE_OLD -> R.string.media_sort_date_old
        MediaSort.SIZE_BIG -> R.string.media_sort_size_big
        MediaSort.SIZE_SMALL -> R.string.media_sort_size_small
    },
)

@Composable
internal fun ChoiceDialog(title: String, options: List<String>, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                options.forEachIndexed { i, label ->
                    FocusRow(onClick = { onPick(i) }, modifier = if (i == 0) Modifier.focusRequester(first) else Modifier) {
                        Text(label, Modifier.padding(horizontal = 12.dp, vertical = 10.dp), style = MaterialTheme.typography.bodyLarge)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text(str(R.string.cancel)) } },
    )
}

@Composable
private fun HomePane(vm: MediaViewModel, onAdd: () -> Unit) {
    val sources by vm.sources.collectAsStateWithLifecycle()
    val recent by vm.recent.collectAsStateWithLifecycle()
    val lists by vm.playlists.collectAsStateWithLifecycle()
    var removeSource by remember { mutableStateOf<MediaSourceDef?>(null) }
    var listActions by remember { mutableStateOf<de.iptvplayer.core.MediaPlaylist?>(null) }
    val first = remember { FocusRequester() }
    LaunchedEffect(sources.isEmpty()) { runCatching { first.requestFocus() } }
    val df = remember { DateFormat.getDateInstance(DateFormat.MEDIUM) }

    if (sources.isEmpty()) {
        Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(MediaIcons.Media, null, tint = AppColors.textDim, modifier = Modifier.size(56.dp))
            Text(str(R.string.media_empty_home), color = AppColors.textDim, modifier = Modifier.padding(16.dp))
            Button(onClick = onAdd, modifier = Modifier.focusRequester(first)) { Text(str(R.string.media_add_source)) }
        }
        return
    }
    LazyColumn(Modifier.fillMaxSize()) {
        item { SectionLabel(str(R.string.media_sources)) }
        itemsIndexed(sources) { i, s ->
            FocusRow(onClick = { vm.openSource(s.id) }, onLongClick = { removeSource = s }, modifier = if (i == 0) Modifier.focusRequester(first) else Modifier) {
                Icon(sourceIcon(s.type), null, tint = AppColors.accent, modifier = Modifier.padding(12.dp).size(26.dp))
                Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                    Text(s.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(sourceSubtitle(s), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text(str(R.string.media_hold_to_remove), style = MaterialTheme.typography.labelSmall, color = AppColors.textDim, modifier = Modifier.padding(end = 12.dp))
            }
        }
        if (recent.isNotEmpty()) {
            item { SectionLabel(str(R.string.media_recent)) }
            itemsIndexed(recent) { _, r ->
                FocusRow(onClick = { vm.openRef(r.item) }) {
                    Icon(kindIcon(r.item.kind), null, tint = AppColors.textDim, modifier = Modifier.padding(12.dp).size(24.dp))
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(safeLabel(r.item.name), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            (vm.source(r.item.source)?.name ?: "") + " · " + df.format(Date(r.updated.toLong() * 1000)),
                            style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 1,
                        )
                        if (r.durationMs > 0u) {
                            LinearProgressIndicator(
                                progress = { (r.positionMs.toFloat() / r.durationMs.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.padding(top = 4.dp).fillMaxWidth(0.5f).height(3.dp), color = AppColors.accent, trackColor = AppColors.surfaceHigh,
                            )
                        }
                    }
                }
            }
            item { TextButton(onClick = { vm.clearHistory() }) { Text(str(R.string.media_clear_history)) } }
        }
        if (lists.isNotEmpty()) {
            item { SectionLabel(str(R.string.media_playlists)) }
            itemsIndexed(lists) { _, p ->
                FocusRow(onClick = { listActions = p }) {
                    Icon(MediaIcons.Queue, null, tint = AppColors.textDim, modifier = Modifier.padding(12.dp).size(24.dp))
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(p.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(str(R.string.media_items_count, p.count.toInt()), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim)
                    }
                }
            }
        }
    }
    removeSource?.let { s ->
        AlertDialog(
            onDismissRequest = { removeSource = null },
            title = { Text(str(R.string.media_remove_source)) },
            text = { Text(str(R.string.media_remove_confirm, s.name)) },
            confirmButton = { TextButton(onClick = { vm.removeSource(s.id); removeSource = null }) { Text(str(R.string.delete)) } },
            dismissButton = { TextButton(onClick = { removeSource = null }) { Text(str(R.string.cancel)) } },
        )
    }
    listActions?.let { p ->
        ChoiceDialog(
            p.name, listOf(str(R.string.media_play), str(R.string.media_shuffle), str(R.string.delete)),
            onPick = { i ->
                when (i) { 0 -> vm.playPlaylist(p.id, false); 1 -> vm.playPlaylist(p.id, true); else -> vm.deletePlaylist(p.id) }
                listActions = null
            },
            onDismiss = { listActions = null },
        )
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = AppColors.textDim, modifier = Modifier.padding(start = 12.dp, top = 14.dp, bottom = 4.dp))
}

internal fun sourceIcon(t: SourceType): ImageVector = when (t) {
    SourceType.SAF -> MediaIcons.Folder
    SourceType.DEVICE -> MediaIcons.Device
    SourceType.SMB -> MediaIcons.Network
}

internal fun kindIcon(k: MediaKind): ImageVector = when (k) {
    MediaKind.FOLDER -> MediaIcons.Folder
    MediaKind.VIDEO -> SectionIcons.Movies
    MediaKind.AUDIO -> MediaIcons.Music
    MediaKind.IMAGE -> MediaIcons.Photo
    else -> MediaIcons.Media
}

private fun sourceSubtitle(s: MediaSourceDef): String = when (s.type) {
    SourceType.SMB -> s.smb?.let { "\\\\${it.host}\\${it.share}" }.orEmpty()
    SourceType.DEVICE -> s.location
    SourceType.SAF -> str(R.string.media_source_saf)
}

@Composable
private fun BrowserPane(vm: MediaViewModel) {
    val st by vm.browser.collectAsStateWithLifecycle()
    val backend = st.sourceId?.let { vm.backend(it) } ?: return
    val restore = st.crumbs.lastOrNull()?.focusIndex ?: 0
    val req = remember(st.crumbs.size, st.sourceId) { FocusRequester() }
    val firstReq = remember(st.crumbs.size, st.sourceId) { FocusRequester() }
    val gridState = rememberLazyGridState()
    val listState = rememberLazyListState()
    LaunchedEffect(st.entries, st.grid) {
        if (st.entries.isEmpty()) return@LaunchedEffect
        val idx = restore.coerceIn(0, st.entries.lastIndex)
        if (st.grid) gridState.scrollToItem(idx) else listState.scrollToItem(idx)
        kotlinx.coroutines.yield()
        runCatching { req.requestFocus() }
    }
    when {
        st.loading && st.entries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        st.error != null -> Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("⚠ ${st.error}", color = AppColors.warning, modifier = Modifier.padding(16.dp))
            Button(onClick = { vm.reload() }, modifier = Modifier.focusRequester(firstReq)) { Text(str(R.string.media_refresh)) }
            LaunchedEffect(Unit) { runCatching { firstReq.requestFocus() } }
        }
        st.entries.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(str(R.string.media_empty_folder), color = AppColors.textDim)
        }
        st.grid -> LazyVerticalGrid(
            GridCells.Adaptive(150.dp), Modifier.fillMaxSize(), state = gridState,
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            itemsIndexed(st.entries, key = { _, n -> n.locator }) { i, n ->
                MediaTile(backend, n, if (i == restore) Modifier.focusRequester(req) else Modifier) { vm.openNode(n, i) }
            }
        }
        else -> LazyColumn(Modifier.fillMaxSize(), state = listState) {
            itemsIndexed(st.entries, key = { _, n -> n.locator }) { i, n ->
                MediaRowItem(backend, n, if (i == restore) Modifier.focusRequester(req) else Modifier) { vm.openNode(n, i) }
            }
        }
    }
}

@Composable
private fun rememberThumb(backend: MediaBackend, node: MediaNode, px: Int): androidx.compose.ui.graphics.ImageBitmap? {
    val wants = node.kind == MediaKind.IMAGE || node.kind == MediaKind.VIDEO || node.kind == MediaKind.AUDIO
    val key = MediaThumbs.key(backend, node, px)
    val bmp by produceState(initialValue = if (wants) MediaThumbs.cached(key) else null, key) {
        if (wants && value == null) value = MediaThumbs.load(backend, node, px)
    }
    return bmp?.asImageBitmap()
}

@Composable
private fun MediaTile(backend: MediaBackend, node: MediaNode, modifier: Modifier, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val thumb = rememberThumb(backend, node, 320)
    val shape = themeShape(12)
    Column(
        modifier.clip(shape)
            .background(if (focused) AppColors.surfaceHigh else AppColors.surface)
            .then(if (focused) Modifier.border(2.dp, AppColors.accent, shape) else Modifier)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(6.dp),
    ) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.4f).clip(themeShape(8)).background(AppColors.solidHigh), contentAlignment = Alignment.Center) {
            if (thumb != null) {
                Image(thumb, node.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                if (node.kind == MediaKind.VIDEO) {
                    Icon(MediaIcons.Play, null, tint = Color.White.copy(alpha = 0.9f), modifier = Modifier.size(30.dp))
                }
            } else {
                Icon(kindIcon(node.kind), null, tint = if (node.kind == MediaKind.FOLDER) AppColors.accent else AppColors.textDim, modifier = Modifier.size(40.dp))
            }
        }
        Text(safeLabel(node.name), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp, start = 2.dp, end = 2.dp))
    }
}

@Composable
private fun MediaRowItem(backend: MediaBackend, node: MediaNode, modifier: Modifier, onClick: () -> Unit) {
    val ctx = LocalContext.current
    val thumb = rememberThumb(backend, node, 160)
    FocusRow(onClick = onClick, modifier = modifier) {
        Box(Modifier.padding(6.dp).size(56.dp).clip(themeShape(8)).background(AppColors.solidHigh), contentAlignment = Alignment.Center) {
            if (thumb != null) Image(thumb, node.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(kindIcon(node.kind), null, tint = if (node.kind == MediaKind.FOLDER) AppColors.accent else AppColors.textDim, modifier = Modifier.size(26.dp))
        }
        Column(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 6.dp)) {
            Text(safeLabel(node.name), style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (node.kind != MediaKind.FOLDER) {
                val date = if (node.modified > 0) DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(node.modified)) else ""
                Text("${Formatter.formatShortFileSize(ctx, node.size)}  $date", style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 1)
            }
        }
    }
}

@Composable
private fun AddSourcePage(vm: MediaViewModel, onSmb: () -> Unit, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    var storages by remember { mutableStateOf<List<java.io.File>?>(null) }

    val tree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val name = runCatching { android.provider.DocumentsContract.getTreeDocumentId(uri).substringAfterLast('/').substringAfterLast(':') }.getOrNull()?.takeIf { it.isNotBlank() } ?: str(R.string.media_source_saf)
            vm.addSource(MediaSourceDef(MediaSourceDef.newId(), name.take(80), SourceType.SAF, uri.toString()))
            onDone()
        }
    }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
        if (granted.values.any { it }) {
            val roots = DeviceBackend.roots(ctx)
            if (roots.isEmpty()) vm.notify(str(R.string.media_no_storage)) else storages = roots
        } else vm.notify(str(R.string.media_permission_needed))
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SettingsEntry(str(R.string.media_source_saf), str(R.string.media_source_saf_hint), Modifier.focusRequester(first)) {
            vm.notify(null)
            try { tree.launch(null) } catch (_: ActivityNotFoundException) { vm.notify(str(R.string.media_no_picker)) }
        }
        SettingsEntry(str(R.string.media_source_device), str(R.string.media_source_device_hint)) {
            vm.notify(null)
            val needed = if (Build.VERSION.SDK_INT >= 33)
                arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
            else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            perms.launch(needed)
        }
        SettingsEntry(str(R.string.media_source_smb), str(R.string.media_source_smb_hint), onClick = onSmb)
    }
    storages?.let { roots ->
        ChoiceDialog(
            str(R.string.media_pick_storage), roots.map { it.path },
            onPick = { i ->
                val f = roots[i]
                vm.addSource(MediaSourceDef(MediaSourceDef.newId(), f.name.ifEmpty { f.path }.take(80), SourceType.DEVICE, f.path))
                storages = null
                onDone()
            },
            onDismiss = { storages = null },
        )
    }
}

@Composable
private fun SmbSourceForm(vm: MediaViewModel, onDone: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    var share by remember { mutableStateOf("") }
    var folder by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var domain by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(str(R.string.media_smb_hint), style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, modifier = Modifier.padding(start = 12.dp, bottom = 6.dp))
        FieldRow(str(R.string.media_name), name, Modifier.focusRequester(first), max = 80) { name = it }
        FieldRow(str(R.string.backup_smb_host), host, max = 253, keyboard = KeyboardType.Uri) { host = it }
        FieldRow(str(R.string.backup_smb_port), port, placeholder = "445", max = 5, keyboard = KeyboardType.Number) { port = it.filter(Char::isDigit) }
        FieldRow(str(R.string.backup_smb_share), share, max = 80) { share = it }
        FieldRow(str(R.string.backup_smb_folder), folder, max = 200) { folder = it }
        FieldRow(str(R.string.username), user, max = 128) { user = it }
        FieldRow(str(R.string.password), pass, secret = true, max = 256, keyboard = KeyboardType.Password) { pass = it }
        FieldRow(str(R.string.backup_smb_domain), domain, max = 128) { domain = it }
        error?.let { Text("⚠ $it", color = AppColors.warning, style = MaterialTheme.typography.bodyMedium) }
        if (busy) Text(str(R.string.media_connecting), color = AppColors.accent)
        else Button(onClick = {
            val p = port.toIntOrNull()
            if (port.isNotEmpty() && (p == null || p !in 1..65535)) { error = str(R.string.backup_smb_bad_port); return@Button }
            val target = SmbTarget(host.trim(), (p ?: 0).toUShort(), share.trim(), folder.trim(), user.trim(), pass, domain.trim())
            busy = true; error = null
            scope.launch {
                try {
                    vm.testSmb(target)
                    val label = name.trim().ifEmpty { "${target.host}\\${target.share}" }
                    vm.addSource(MediaSourceDef(MediaSourceDef.newId(), label.take(80), SourceType.SMB, "", target))
                    onDone()
                } catch (e: Throwable) {
                    error = vm.describe(e)
                }
                busy = false
            }
        }) { Text(str(R.string.media_save_test)) }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
internal fun FieldRow(
    label: String, value: String, modifier: Modifier = Modifier, secret: Boolean = false, placeholder: String = "", max: Int = 200,
    keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit,
) {
    var editing by remember { mutableStateOf(false) }
    val shown = when {
        value.isEmpty() -> placeholder.ifEmpty { "–" }
        secret -> "•".repeat(value.length.coerceAtMost(16))
        else -> value
    }
    FocusRow(onClick = { editing = true }, modifier = modifier) {
        Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.labelMedium, color = AppColors.accent)
            Text(
                shown, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (value.isEmpty()) AppColors.textDim else AppColors.text,
            )
        }
    }
    if (editing) FieldEditDialog(label, value, secret, max, keyboard, onDismiss = { editing = false }) { onChange(it.take(max)); editing = false }
}

@Composable
private fun FieldEditDialog(title: String, initial: String, secret: Boolean, max: Int, keyboard: KeyboardType, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                text, { text = it.take(max) }, singleLine = true,
                visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = androidx.compose.ui.text.input.ImeAction.Done),
                keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onConfirm(text.trim().takeIf { !secret } ?: text) }),
                modifier = Modifier.fillMaxWidth().focusRequester(focus),
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(text.trim().takeIf { !secret } ?: text) }) { Text(str(R.string.done)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(str(R.string.cancel)) } },
    )
}
