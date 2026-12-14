package de.iptvplayer.app.ui

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.iptvplayer.app.player.PlayerViewModel
import de.iptvplayer.app.player.VodPlayback
import de.iptvplayer.app.player.longOkKey
import de.iptvplayer.core.Episode
import de.iptvplayer.core.Group
import de.iptvplayer.core.MovieDetails
import de.iptvplayer.core.SeriesDetails
import de.iptvplayer.core.VodDetails
import de.iptvplayer.core.VodItem
import de.iptvplayer.core.VodKind
import de.iptvplayer.core.VodResume
import de.iptvplayer.core.VodSort
import de.iptvplayer.core.displayName
import de.iptvplayer.core.vodDisplayName

/** Umschalter Live-TV / Filme / Serien oben in der Übersicht. */
@Composable
fun SectionTabs(section: Section, onSelect: (Section) -> Unit) {
    // Symbole statt Text; der Name erscheint beim aktiven bzw. fokussierten Bereich daneben.
    Row(
        Modifier.padding(horizontal = 12.dp, vertical = 2.dp)
            .clip(RoundedCornerShape(22.dp))
            .background(AppColors.surface)
            .glassBorder(RoundedCornerShape(22.dp))
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Section.entries.forEach { s ->
            val interaction = remember { MutableInteractionSource() }
            val focused by interaction.collectIsFocusedAsState()
            val active = s == section
            val bg by animateColorAsState(
                when {
                    active -> AppColors.accent
                    focused -> AppColors.surfaceHigh
                    else -> Color.Transparent
                },
                label = "tabBg",
            )
            val fg = if (active) AppColors.onAccent else if (focused) AppColors.text else AppColors.textDim
            Row(
                Modifier.clip(RoundedCornerShape(18.dp))
                    .background(bg)
                    .then(if (focused) Modifier.border(1.5.dp, AppColors.text.copy(alpha = 0.8f), RoundedCornerShape(18.dp)) else Modifier)
                    .combinedClickableCompat(interaction) { onSelect(s) }
                    .semantics(mergeDescendants = true) { contentDescription = s.title }
                    .padding(horizontal = 14.dp, vertical = 7.dp)
                    .animateContentSize(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(SectionIcons.of(s), contentDescription = null, tint = fg, modifier = Modifier.size(22.dp))
                if (active || focused) {
                    Text(
                        s.title, style = MaterialTheme.typography.labelLarge, color = fg,
                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1,
                        modifier = Modifier.padding(start = 8.dp),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.combinedClickableCompat(interaction: MutableInteractionSource, onClick: () -> Unit) =
    combinedClickable(interactionSource = interaction, indication = null, onClick = onClick)

private fun episodeKey(e: Episode) = "e:${e.id}"

private fun durationText(secs: UInt?): String? = secs?.toInt()?.takeIf { it > 0 }?.let {
    val h = it / 3600
    val m = it / 60 % 60
    if (h > 0) "$h Std. $m Min." else "$m Min."
}

private fun clockText(ms: Long): String {
    val t = ms / 1000
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}

/** Filme oder Serien: Kategorien links (Handy: erst Kategorien), Poster-Raster rechts. */
@Composable
fun VodScreen(kind: VodKind, vm: VodViewModel, player: PlayerViewModel, detail: VodItem?, onDetail: (VodItem?) -> Unit, tabs: @Composable () -> Unit, onSettings: () -> Unit) {
    val lists by vm.lists.collectAsStateWithLifecycle()
    val import by vm.import.collectAsStateWithLifecycle()
    val st = lists.getValue(kind)
    var editCats by rememberSaveable(kind) { mutableStateOf(false) }
    var searching by rememberSaveable(kind) { mutableStateOf(false) }
    var phoneShowsItems by rememberSaveable(kind) { mutableStateOf(false) }
    LaunchedEffect(kind) { vm.open(kind) }
    // Raster-Position und zuletzt gewähltes Poster überleben die Detailseite (Raster verlässt dann die Komposition).
    val gridState = rememberSaveable(kind, st.selected, saver = LazyGridState.Saver) { LazyGridState() }
    var restoreKey by rememberSaveable(kind) { mutableStateOf<String?>(null) }
    val openDetail: (VodItem?) -> Unit = { item -> restoreKey = item?.let { "${it.kind}|${it.id}" }; onDetail(item) }

    if (detail != null && detail.kind == kind) {
        BackHandler { onDetail(null) }
        VodDetailScreen(detail, vm, player, onClose = { onDetail(null) })
        return
    }
    val noun = if (kind == VodKind.MOVIE) "Filme" else "Serien"
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 600.dp
        val catWidth = if (maxWidth < 900.dp) 240.dp else 280.dp
        // Handy quer: wenig Höhe → kompakter Kopf, kleinere Poster.
        val low = maxHeight < 500.dp
        val showItems = wide || phoneShowsItems || searching
        val header = rememberHeaderFocus(enabled = wide && !editCats && !searching)
        Column(Modifier.fillMaxSize().padding(horizontal = if (wide) 24.dp else 12.dp, vertical = 4.dp)) {
            Row(Modifier.fillMaxWidth().height(HEADER_HEIGHT).then(header), verticalAlignment = Alignment.CenterVertically) {
                if (!wide && showItems && !editCats) {
                    HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück") { phoneShowsItems = false; searching = false; vm.search(kind, "") }
                }
                val title = when {
                    editCats -> "Kategorien auswählen"
                    searching -> "Suche in $noun · " + categoryTitle(st.selected)
                    !wide && phoneShowsItems -> categoryTitle(st.selected)
                    else -> null
                }
                // Eine Kopfzeile: Tabs links (bzw. Unter-Titel), Aktionen rechts.
                Box(Modifier.weight(1f)) {
                    if (title == null) tabs()
                    else Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (editCats) {
                    HeaderIcon(Icons.Filled.Check, "Fertig", tint = AppColors.accent) { editCats = false }
                } else {
                    if (!searching && st.selected != VOD_CONTINUE && st.selected != VOD_FAVORITES) SortPicker(st.sort) { vm.setSort(kind, it) }
                    HeaderIcon(if (searching) Icons.Filled.Close else Icons.Filled.Search, "Suchen") {
                        searching = !searching
                        if (!searching) vm.search(kind, "")
                    }
                    HeaderIcon(Icons.AutoMirrored.Filled.List, "Kategorien ein-/ausblenden") { editCats = true }
                    HeaderIcon(Icons.Filled.Settings, "Einstellungen", onClick = onSettings)
                }
            }
            val count = import.summary?.let { if (kind == VodKind.MOVIE) it.movies else it.series }?.toInt()
            val status = when {
                import.loading -> "$noun werden geladen … (kann einige Minuten dauern)"
                import.error != null -> "⚠ ${import.error}"
                count == 0 -> "⚠ Keine $noun gefunden" + (import.summary?.note?.let { " – $it" } ?: "") + ". Einstellungen → Neu laden"
                else -> null
            }
            status?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = if (it.startsWith("⚠")) AppColors.warning else AppColors.textDim,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(bottom = 4.dp))
            }
            if (editCats) {
                BackHandler { editCats = false }
                GroupEditor(
                    st.categories.map { Group(it.name, it.count) }, st.hidden, { names, hidden -> vm.setHidden(kind, names, hidden) },
                    help = "Haken = Kategorie wird bei $noun angezeigt. Auswahl wird gespeichert.", noun = "Kategorien",
                )
                return@Column
            }
            if (searching) {
                BackHandler { searching = false; vm.search(kind, "") }
                SearchField(st.query) { vm.search(kind, it) }
            }
            if (import.loading && st.categories.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                return@Column
            }
            val cats = st.categories.filter { groupKey(it.name) !in st.hidden }
            if (wide) {
                Row(Modifier.fillMaxSize()) {
                    if (!searching) {
                        CategoryList(cats, st.selected, Modifier.width(catWidth).fillMaxHeight().glassPanel()) { vm.select(kind, it) }
                        Spacer(Modifier.width(16.dp))
                    }
                    ItemsPane(st, if (low) 92.dp else if (wide) 112.dp else 104.dp, vm, player, openDetail, gridState, restoreKey, { restoreKey = null }, Modifier.weight(1f).fillMaxHeight().glassPanel())
                }
            } else if (showItems) {
                if (phoneShowsItems) BackHandler { phoneShowsItems = false }
                ItemsPane(st, if (low) 92.dp else if (wide) 112.dp else 104.dp, vm, player, openDetail, gridState, restoreKey, { restoreKey = null }, Modifier.fillMaxSize())
            } else {
                CategoryList(cats, st.selected, Modifier.fillMaxSize()) { vm.select(kind, it); phoneShowsItems = true }
            }
        }
    }
}

private fun sortLabel(s: VodSort) = when (s) {
    VodSort.ADDED -> "Neueste"
    VodSort.NAME -> "Name A–Z"
    VodSort.YEAR -> "Jahr"
    VodSort.RATING -> "Bewertung"
}

/** Kleiner Knopf „⇅ Neueste“ mit Auswahlmenü (D-Pad: OK öffnet, ▲▼ wählt). */
@Composable
private fun SortPicker(sort: VodSort, onSelect: (VodSort) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Box {
        Text(
            "⇅ ${sortLabel(sort)}",
            style = MaterialTheme.typography.labelLarge,
            color = AppColors.text,
            maxLines = 1,
            modifier = Modifier.clip(RoundedCornerShape(16.dp))
                .background(if (focused) AppColors.accent.copy(alpha = 0.35f) else AppColors.surface)
                .combinedClickableCompat(interaction) { open = true }
                .padding(horizontal = 12.dp, vertical = 6.dp),
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            VodSort.entries.forEach { s ->
                DropdownMenuItem(
                    text = { Text((if (s == sort) "✓ " else "    ") + sortLabel(s)) },
                    onClick = { open = false; onSelect(s) },
                )
            }
        }
    }
}

private fun categoryTitle(key: String) = when (key) {
    VOD_CONTINUE -> "Weiterschauen"
    VOD_FAVORITES -> "Merkliste"
    VOD_ALL -> "Alle"
    else -> displayName(key).name
}

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val (exit, exitActions) = rememberTextFieldExit()
    OutlinedTextField(
        value = query, onValueChange = onChange, singleLine = true,
        label = { Text("Titel suchen") },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = exitActions,
        modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp).focusRequester(focus).then(exit),
    )
}

@Composable
private fun CategoryList(cats: List<de.iptvplayer.core.VodCategory>, selected: String, modifier: Modifier, onSelect: (String) -> Unit) {
    LazyColumn(modifier) {
        item { FocusRow(onClick = { onSelect(VOD_CONTINUE) }, highlighted = selected == VOD_CONTINUE) { Text("▶  Weiterschauen", Modifier.weight(1f)) } }
        item { FocusRow(onClick = { onSelect(VOD_FAVORITES) }, highlighted = selected == VOD_FAVORITES) { Text("★  Merkliste", Modifier.weight(1f)) } }
        item { FocusRow(onClick = { onSelect(VOD_ALL) }, highlighted = selected == VOD_ALL) { Text("Alle", Modifier.weight(1f)) } }
        items(cats, key = { "c|" + it.name }) { c ->
            val dn = remember(c.name) { displayName(c.name) }
            FocusRow(onClick = { onSelect(c.name) }, highlighted = selected == c.name) {
                Text(dn.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    color = if (selected == c.name) AppColors.accent else AppColors.text)
                dn.country?.let { Chip(it) }
                Text("${c.count}", style = MaterialTheme.typography.labelSmall, color = AppColors.textDim, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

@Composable
private fun ItemsPane(
    st: VodListState, posterMin: androidx.compose.ui.unit.Dp, vm: VodViewModel, player: PlayerViewModel, onDetail: (VodItem?) -> Unit,
    gridState: LazyGridState, restoreKey: String?, onRestored: () -> Unit, modifier: Modifier,
) {
    when {
        st.loadingItems && st.items.isEmpty() && st.resume.isEmpty() ->
            Box(modifier, contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        st.selected == VOD_CONTINUE && (st.query.isBlank() || st.resume.isNotEmpty()) -> ResumeList(st.resume, vm, player, onDetail, modifier)
        st.items.isEmpty() -> Box(modifier, contentAlignment = Alignment.Center) {
            Text(
                when {
                    st.query.isNotBlank() -> "Keine Treffer"
                    st.selected == VOD_FAVORITES -> "Merkliste ist leer – in der Detailansicht „Merken“ wählen"
                    else -> "Keine Titel"
                },
                color = AppColors.textDim,
            )
        }
        else -> LazyVerticalGrid(
            GridCells.Adaptive(posterMin), modifier, state = gridState,
            horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Suche über mehrere Kategorien: anzeigen, in welcher der Titel gefunden wurde.
            val searching = st.query.isNotBlank() && (st.selected == VOD_ALL || st.selected == VOD_FAVORITES)
            items(st.items, key = { "${it.kind}|${it.id}" }) { item ->
                val focus = remember { FocusRequester() }
                if (restoreKey == "${item.kind}|${item.id}") LaunchedEffect(Unit) { runCatching { focus.requestFocus() }; onRestored() }
                PosterCard(item, onClick = { onDetail(item) }, category = if (searching) item.category else null, modifier = Modifier.focusRequester(focus))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PosterCard(item: VodItem, onClick: () -> Unit, modifier: Modifier = Modifier, onLongClick: (() -> Unit)? = null, progress: Float? = null, subtitle: String? = null, category: String? = null) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val dn = remember(item.name) { vodDisplayName(item.name) }
    val shape = RoundedCornerShape(12.dp)
    val scale by animateFloatAsState(if (focused) 1.06f else 1f, label = "posterScale")
    val elevation by animateDpAsState(if (focused) 14.dp else 0.dp, label = "posterShadow")
    Column(
        modifier.zIndex(if (focused) 1f else 0f)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .shadow(elevation, shape, ambientColor = AppColors.accent, spotColor = AppColors.accent)
            .clip(shape)
            .background(if (focused) AppColors.surfaceHigh else Color.Transparent)
            .then(if (focused) Modifier.border(1.5.dp, AppColors.accent, shape) else Modifier)
            .then(if (onLongClick != null) Modifier.longOkKey(onLongClick) else Modifier)
            .combinedClickable(interactionSource = interaction, indication = null, onClick = onClick, onLongClick = onLongClick)
            .padding(4.dp),
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            PosterImage(item.poster, dn.name, maxWidth)
        }
        if (progress != null) {
            Box(Modifier.fillMaxWidth().padding(top = 3.dp).height(3.dp).background(AppColors.surfaceHigh)) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(progress.coerceIn(0f, 1f)).background(AppColors.accent))
            }
        }
        Text(dn.name, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
            color = if (focused) AppColors.accent else AppColors.text, modifier = Modifier.padding(top = 4.dp))
        val meta = subtitle ?: listOfNotNull(item.year?.toString(), item.rating?.let { "★ %.1f".format(it) }).joinToString(" · ")
        if (meta.isNotEmpty()) Text(meta, style = MaterialTheme.typography.labelSmall, color = AppColors.textDim, maxLines = 1)
        category?.let { c ->
            val d = remember(c) { displayName(c) }
            Text("📁 " + listOfNotNull(d.country, d.name).joinToString(" · "), style = MaterialTheme.typography.labelSmall,
                color = AppColors.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** „Weiterschauen“: OK spielt direkt weiter, langes OK entfernt den Eintrag. */
@Composable
private fun ResumeList(list: List<VodResume>, vm: VodViewModel, player: PlayerViewModel, onDetail: (VodItem?) -> Unit, modifier: Modifier) {
    if (list.isEmpty()) {
        Box(modifier, contentAlignment = Alignment.Center) { Text("Noch nichts angefangen", color = AppColors.textDim) }
        return
    }
    val scope = rememberCoroutineScope()
    LazyVerticalGrid(GridCells.Adaptive(150.dp), modifier, horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        items(list, key = { "${it.item.kind}|${it.item.id}" }) { r ->
            val sub = r.episode?.let { "S${it.season} E${it.number} · " + if (r.positionMs == 0uL) "als Nächstes" else clockText(r.positionMs.toLong()) }
                ?: clockText(r.positionMs.toLong())
            PosterCard(
                r.item,
                onClick = {
                    val url = r.episode?.url ?: r.item.url
                    when {
                        url == null -> onDetail(r.item)
                        // Folgenliste laden, damit danach automatisch die nächste Folge kommt.
                        r.episode != null -> scope.launch {
                            val all = vm.seriesDetails(r.item.id).getOrNull()?.seasons?.flatMap { it.episodes }.orEmpty()
                            player.startVod(VodPlayback(r.item, r.episode, url, all), r.positionMs.toLong())
                        }
                        else -> player.startVod(VodPlayback(r.item, r.episode, url), r.positionMs.toLong())
                    }
                },
                onLongClick = { vm.forget(r.item) },
                progress = if (r.durationMs > 0u) r.positionMs.toFloat() / r.durationMs.toFloat() else null,
                subtitle = sub,
            )
        }
    }
}

@Composable
private fun PlotText(plot: String?, lines: Int) {
    plot?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = lines, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)) }
}

/** Detailansicht: Poster, Infos, Abspielen/Fortsetzen, Merkliste; bei Serien Staffeln und Folgen. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun VodDetailScreen(item: VodItem, vm: VodViewModel, player: PlayerViewModel, onClose: () -> Unit) {
    var movie by remember(item) { mutableStateOf<MovieDetails?>(null) }
    var series by remember(item) { mutableStateOf<SeriesDetails?>(null) }
    var error by remember(item) { mutableStateOf<String?>(null) }
    var favorite by remember(item) { mutableStateOf(false) }
    var positions by remember(item) { mutableStateOf<Map<String, Pair<Long, Long>>>(emptyMap()) }
    var season by rememberSaveable(item.id) { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(item) {
        favorite = vm.isFavorite(item)
        if (item.kind == VodKind.MOVIE) {
            vm.movieDetails(item.id).onSuccess { movie = it }.onFailure { error = it.message }
            positions = vm.positions(listOf("m:${item.id}"))
        } else {
            vm.seriesDetails(item.id).onSuccess { s ->
                series = s
                positions = vm.positions(s.seasons.flatMap { it.episodes }.map(::episodeKey))
                // Staffel der zuletzt gesehenen Folge vorauswählen.
                val last = s.seasons.indexOfFirst { se -> se.episodes.any { positions.containsKey(episodeKey(it)) } }
                if (season == 0 && last > 0) season = last
            }.onFailure { error = it.message }
        }
        runCatching { playFocus.requestFocus() }
    }
    val info: VodDetails? = movie?.info ?: series?.info
    val rawName = info?.name?.takeIf { it.isNotBlank() } ?: item.name
    val dn = remember(rawName) { vodDisplayName(rawName) }
    // Poster der Liste zuerst (wird im Raster schon angezeigt), sonst das aus den Details.
    val poster = item.poster ?: info?.poster
    Column(Modifier.fillMaxSize().padding(horizontal = 24.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            HeaderIcon(Icons.AutoMirrored.Filled.ArrowBack, "Zurück", onClick = onClose)
            Text(dn.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 4.dp).weight(1f, fill = false))
            dn.tags.forEach { Spacer(Modifier.width(6.dp)); Chip(it, AppColors.accent) }
            dn.country?.let { Spacer(Modifier.width(6.dp)); Chip(it) }
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 600.dp
            val posterWidth = if (maxHeight < 500.dp) 130.dp else 180.dp
            val episodes = series?.seasons?.getOrNull(season)?.episodes.orEmpty()
            // Alle Folgen in Reihenfolge: „Nächste Folge“ geht auch in die nächste Staffel.
            val allEpisodes = remember(series) { series?.seasons?.flatMap { it.episodes }.orEmpty() }
            val meta = listOfNotNull(
                (item.year ?: info?.release?.take(4)?.toUIntOrNull())?.toString(),
                (info?.rating ?: item.rating)?.let { "★ %.1f".format(it) },
                durationText(info?.durationSecs),
                info?.genre,
            ).joinToString(" · ")
            val facts: @Composable () -> Unit = {
                if (meta.isNotEmpty()) Text(meta, style = MaterialTheme.typography.bodyMedium, color = AppColors.textDim)
                if (wide) PlotText(info?.plot ?: item.plot, 6)
                info?.cast?.let { Text("Mit: $it", style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp)) }
                info?.director?.let { Text("Regie: $it", style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            // Knöpfe: breit nebeneinander (umbrechend), schmal untereinander in voller Breite.
            val actions: @Composable () -> Unit = {
                val btn = if (wide) Modifier else Modifier.fillMaxWidth()
                if (item.kind == VodKind.MOVIE) {
                    val url = movie?.url ?: item.url
                    val pos = positions["m:${item.id}"]?.first ?: 0L
                    if (url != null) {
                        Button(onClick = { player.startVod(VodPlayback(item, null, url), pos) }, modifier = btn.focusRequester(playFocus)) {
                            Text(if (pos > 30_000) "▶ Fortsetzen (${clockText(pos)})" else "▶ Abspielen", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (pos > 30_000) OutlinedButton(onClick = { player.startVod(VodPlayback(item, null, url), 0) }, modifier = btn) { Text("Von vorn", maxLines = 1) }
                    }
                } else {
                    // Weiterschauen: zuletzt angefangene Folge, sonst erste Folge.
                    val all = allEpisodes
                    val started = all.lastOrNull { positions.containsKey(episodeKey(it)) }
                    val target = started ?: all.firstOrNull()
                    if (target != null) {
                        val pos = positions[episodeKey(target)]?.first ?: 0L
                        Button(onClick = { player.startVod(VodPlayback(item, target, target.url, all), pos) }, modifier = btn.focusRequester(playFocus)) {
                            Text(if (started != null) "▶ S${target.season} E${target.number} fortsetzen" else "▶ Erste Folge", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
                OutlinedButton(onClick = { favorite = !favorite; vm.setFavorite(item, favorite) }, modifier = btn) {
                    Text(if (favorite) "✓ Gemerkt" else "★ Merken", maxLines = 1)
                }
            }
            val errorText: @Composable () -> Unit = {
                error?.let { Text("⚠ $it", color = AppColors.warning, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 6.dp)) }
            }
            // Schmal bzw. linke Spalte bei Serien: Poster + Eckdaten, darunter Text und Knöpfe.
            val compactHeader: @Composable () -> Unit = {
                Column {
                    Row {
                        PosterImage(poster, dn.name, 110.dp)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) { facts() }
                    }
                    PlotText(info?.plot ?: item.plot, 10)
                    errorText()
                    Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { actions() }
                }
            }
            val header: @Composable () -> Unit = {
                if (wide) {
                    Row {
                        PosterImage(poster, dn.name, posterWidth)
                        Spacer(Modifier.width(16.dp))
                        Column(Modifier.weight(1f)) {
                            facts()
                            errorText()
                            FlowRow(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { actions() }
                        }
                    }
                } else {
                    compactHeader()
                }
            }
            if (item.kind == VodKind.MOVIE) {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 8.dp)) { header() }
            } else {
              val seasonsAndEpisodes: LazyListScope.() -> Unit = {
                    val seasons = series?.seasons.orEmpty()
                    if (seasons.size > 1) {
                        item {
                            LazyRow(Modifier.padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                itemsIndexed(seasons) { i, se ->
                                    val interaction = remember { MutableInteractionSource() }
                                    val focused by interaction.collectIsFocusedAsState()
                                    Text(
                                        se.name, color = if (i == season) AppColors.onAccent else AppColors.text,
                                        modifier = Modifier.clip(RoundedCornerShape(16.dp))
                                            .background(if (i == season) AppColors.accent else AppColors.surface)
                                            .then(if (focused) Modifier.border(2.dp, AppColors.text, RoundedCornerShape(16.dp)) else Modifier)
                                            .combinedClickableCompat(interaction) { season = i }
                                            .padding(horizontal = 14.dp, vertical = 6.dp),
                                    )
                                }
                            }
                        }
                    } else {
                        item { Spacer(Modifier.height(10.dp)) }
                    }
                    if (series == null && error == null) item { CircularProgressIndicator(Modifier.padding(16.dp)) }
                    items(episodes, key = { "e|" + it.id }) { e ->
                        val pos = positions[episodeKey(e)]
                        FocusRow(onClick = { player.startVod(VodPlayback(item, e, e.url, allEpisodes), pos?.first ?: 0L) }) {
                            Text("${e.number}", color = AppColors.accent, modifier = Modifier.width(36.dp))
                            e.image?.let { ThumbImage(it, 112.dp); Spacer(Modifier.width(10.dp)) }
                            Column(Modifier.weight(1f)) {
                                Text(e.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                val sub = listOfNotNull(durationText(e.durationSecs), pos?.let { (p, d) ->
                                    if (d > 0 && p >= d * 95 / 100) "✓ gesehen" else "bei ${clockText(p)}"
                                }).joinToString(" · ")
                                if (sub.isNotEmpty()) Text(sub, style = MaterialTheme.typography.labelSmall, color = AppColors.textDim)
                                e.plot?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = AppColors.textDim, maxLines = 2, overflow = TextOverflow.Ellipsis) }
                                if (pos != null && pos.second > 0) {
                                    Box(Modifier.fillMaxWidth(0.5f).padding(top = 3.dp).height(3.dp).background(AppColors.surfaceHigh)) {
                                        Box(Modifier.fillMaxHeight().fillMaxWidth((pos.first.toFloat() / pos.second).coerceIn(0f, 1f)).background(AppColors.accent))
                                    }
                                }
                            }
                        }
                    }
              }
              if (wide) {
                  // Breit: Infos links fest (scrollen nicht mit), Staffeln und Folgen rechts.
                  Row(Modifier.fillMaxSize().padding(top = 8.dp)) {
                      Column(Modifier.weight(0.4f).fillMaxHeight().verticalScroll(rememberScrollState())) { compactHeader() }
                      Spacer(Modifier.width(20.dp))
                      LazyColumn(Modifier.weight(0.6f).fillMaxHeight()) { seasonsAndEpisodes() }
                  }
              } else {
                  LazyColumn(Modifier.fillMaxSize().padding(top = 8.dp)) {
                      item { header() }
                      seasonsAndEpisodes()
                  }
              }
            }
        }
    }
}
