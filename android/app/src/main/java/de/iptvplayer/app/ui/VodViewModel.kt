package de.iptvplayer.app.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.iptvplayer.app.IptvApp
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.GroupVisibility
import de.iptvplayer.core.MovieDetails
import de.iptvplayer.core.SeriesDetails
import de.iptvplayer.core.StoreException
import de.iptvplayer.core.VodCategory
import de.iptvplayer.core.VodItem
import de.iptvplayer.core.VodKind
import de.iptvplayer.core.VodResume
import de.iptvplayer.core.VodSort
import de.iptvplayer.core.VodSummary
import de.iptvplayer.core.searchMatches
import de.iptvplayer.core.vodMovieDetails
import de.iptvplayer.core.vodSeriesDetails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Bereich der Übersicht. */
enum class Section(val title: String) { LIVE("Live-TV"), MOVIES("Filme"), SERIES("Serien") }

fun Section.kind(): VodKind? = when (this) {
    Section.MOVIES -> VodKind.MOVIE
    Section.SERIES -> VodKind.SERIES
    Section.LIVE -> null
}

/** Besondere Einträge in der Kategorienliste (keine gültigen Namen: Steuerzeichen werden beim Import entfernt). */
const val VOD_CONTINUE = "\u0000continue"
const val VOD_FAVORITES = "\u0000fav"
const val VOD_ALL = "\u0000all"

/** Filme/Serien neu laden, wenn der letzte Import älter ist. */
private const val VOD_MAX_AGE_HOURS = 24
private const val PAGE = 3_000u

data class VodListState(
    val categories: List<VodCategory> = emptyList(),
    val hidden: Set<String> = emptySet(),
    val selected: String = VOD_ALL,
    val items: List<VodItem> = emptyList(),
    val resume: List<VodResume> = emptyList(),
    val query: String = "",
    val loadingItems: Boolean = false,
    val sort: VodSort = VodSort.ADDED,
)

class VodViewModel(app: Application) : AndroidViewModel(app) {
    private val iptv = app as IptvApp
    private val store get() = iptv.playlistStore

    data class ImportUi(val loading: Boolean = false, val error: String? = null, val summary: VodSummary? = null, val checked: Boolean = false)
    private val _import = MutableStateFlow(ImportUi())
    val import: StateFlow<ImportUi> = _import.asStateFlow()

    private val _lists = MutableStateFlow(mapOf(VodKind.MOVIE to VodListState(), VodKind.SERIES to VodListState()))
    val lists: StateFlow<Map<VodKind, VodListState>> = _lists.asStateFlow()

    /** Bereich und offene Detailseite überleben den Player (AppRoot verlässt dabei die Komposition). */
    private val _section = MutableStateFlow(Section.LIVE)
    val section: StateFlow<Section> = _section.asStateFlow()
    private val _detail = MutableStateFlow<VodItem?>(null)
    val detail: StateFlow<VodItem?> = _detail.asStateFlow()
    fun showSection(s: Section) { _section.value = s; _detail.value = null }
    fun showDetail(item: VodItem?) { _detail.value = item }

    private var importJob: Job? = null
    private var itemsJob: Job? = null

    fun visibility(kind: VodKind): GroupVisibility = if (kind == VodKind.MOVIE) iptv.movieVisibility else iptv.seriesVisibility

    private fun update(kind: VodKind, change: (VodListState) -> VodListState) =
        _lists.update { it + (kind to change(it.getValue(kind))) }

    /** Beim ersten Öffnen: gespeicherten Stand zeigen, bei Bedarf im Hintergrund neu laden. */
    fun open(kind: VodKind) {
        viewModelScope.launch {
            refreshIfStale()
            reloadCategories(kind)
        }
    }

    /** Beim App-Start und beim ersten Öffnen: neu laden, wenn der letzte Import älter als 24 h ist. */
    fun checkOnStart() {
        viewModelScope.launch { refreshIfStale() }
    }

    private suspend fun refreshIfStale() {
        if (_import.value.checked) return
        _import.update { it.copy(checked = true) }
        val s = withContext(Dispatchers.IO) { runCatching { store.vodSummary() }.getOrNull() }
        _import.update { it.copy(summary = s) }
        val ageH = s?.let { (System.currentTimeMillis() / 1000 - it.importedAtUnix.toLong()) / 3600 }
        // Leer gebliebene Art (z. B. Serien vor 0.5.3): beim Start erneut versuchen.
        if (s == null || ageH == null || ageH >= VOD_MAX_AGE_HOURS || s.movies == 0u || s.series == 0u) refresh()
    }

    /** Filme und Serien vom Server neu laden (dauert bei großen Panels einige Minuten). */
    fun refresh() {
        if (importJob?.isActive == true) return
        importJob = viewModelScope.launch {
            _import.update { it.copy(loading = true, error = null) }
            try {
                val s = withContext(Dispatchers.IO) {
                    val url = iptv.secureStore.loadPlaylistUrl() ?: return@withContext null
                    store.importVod(url)
                }
                _import.update { it.copy(loading = false, summary = s ?: it.summary) }
                VodKind.entries.forEach { reloadCategories(it) }
            } catch (e: CoreException) {
                _import.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    private suspend fun reloadCategories(kind: VodKind) {
        val (cats, hidden, sort) = withContext(Dispatchers.IO) {
            Triple(runCatching { store.vodCategories(kind) }.getOrDefault(emptyList()), visibility(kind).hiddenGroups().toSet(), store.vodSort(kind))
        }
        update(kind) { it.copy(categories = cats, hidden = hidden, sort = sort) }
        select(kind, _lists.value.getValue(kind).selected)
    }

    /** Kategorie (oder Weiterschauen/Merkliste/Alle) wählen und Titel laden. */
    fun select(kind: VodKind, key: String) {
        update(kind) { it.copy(selected = key, query = "", loadingItems = true) }
        loadItems(kind)
    }

    /** Sortierung wählen (wird pro Art gespeichert). */
    fun setSort(kind: VodKind, sort: VodSort) {
        update(kind) { it.copy(sort = sort, loadingItems = true) }
        viewModelScope.launch(Dispatchers.IO) { runCatching { store.setVodSort(kind, sort) } }
        loadItems(kind)
    }

    /** Suche in der aktuellen Kategorie (leer = zurück zur ganzen Kategorie). */
    fun search(kind: VodKind, query: String) {
        update(kind) { it.copy(query = query, loadingItems = true) }
        loadItems(kind, debounce = true)
    }

    private fun loadItems(kind: VodKind, debounce: Boolean = false) {
        itemsJob?.cancel()
        itemsJob = viewModelScope.launch {
            if (debounce) delay(250)
            val st = _lists.value.getValue(kind)
            val hidden = st.hidden.toList()
            val (items, resume) = withContext(Dispatchers.IO) {
                runCatching {
                    // Suche nur in der gewählten Kategorie (Weiterschauen/Merkliste: in dieser Liste).
                    val q = st.query
                    when {
                        st.selected == VOD_CONTINUE -> emptyList<VodItem>() to
                            store.vodContinue(100u).filter { it.item.kind == kind && searchMatches(q, it.item.name) }
                        st.selected == VOD_FAVORITES -> store.vodFavorites(kind).filter { searchMatches(q, it.name) } to emptyList()
                        q.isNotBlank() -> store.vodSearch(kind, q, st.selected.takeIf { it != VOD_ALL }, hidden, 300u) to emptyList()
                        st.selected == VOD_ALL -> store.vodItems(kind, null, hidden, st.sort, 0u, PAGE) to emptyList()
                        else -> store.vodItems(kind, st.selected, emptyList(), st.sort, 0u, PAGE) to emptyList()
                    }
                }.getOrDefault(emptyList<VodItem>() to emptyList())
            }
            update(kind) { it.copy(items = items, resume = resume, loadingItems = false) }
        }
    }

    /** Kategorien ein-/ausblenden (wie Live-Gruppen: einzeln, alle, Filtertreffer). */
    fun setHidden(kind: VodKind, names: List<String?>, hidden: Boolean) {
        if (names.isEmpty()) return
        val keys = names.map(::groupKey).toSet()
        update(kind) { it.copy(hidden = if (hidden) it.hidden + keys else it.hidden - keys) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                visibility(kind).setHiddenMany(names, hidden)
            } catch (e: StoreException) {
                update(kind) { it.copy(hidden = visibility(kind).hiddenGroups().toSet()) }
            }
        }
    }

    // --- Details, Merkliste, Fortschritt ---

    suspend fun movieDetails(id: String): Result<MovieDetails> = withContext(Dispatchers.IO) {
        runCatching { vodMovieDetails(iptv.secureStore.loadPlaylistUrl().orEmpty(), id) }
    }

    suspend fun seriesDetails(id: String): Result<SeriesDetails> = withContext(Dispatchers.IO) {
        runCatching { vodSeriesDetails(iptv.secureStore.loadPlaylistUrl().orEmpty(), id) }
    }

    suspend fun isFavorite(item: VodItem): Boolean =
        withContext(Dispatchers.IO) { runCatching { store.vodIsFavorite(item.kind, item.id) }.getOrDefault(false) }

    fun setFavorite(item: VodItem, favorite: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { store.vodSetFavorite(item, favorite) } }
            if (_lists.value.getValue(item.kind).selected == VOD_FAVORITES) loadItems(item.kind)
        }
    }

    /** Positionen (ms) zu Schlüsseln `m:<id>` / `e:<id>`. */
    suspend fun positions(keys: List<String>): Map<String, Pair<Long, Long>> = withContext(Dispatchers.IO) {
        runCatching { store.vodPositions(keys) }.getOrDefault(emptyList())
            .associate { it.key to (it.positionMs.toLong() to it.durationMs.toLong()) }
    }

    fun forget(item: VodItem) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { store.vodForgetProgress(item.kind, item.id) } }
            loadItems(item.kind)
        }
    }

    /** Nach dem Player: „Weiterschauen“ aktualisieren. */
    fun afterPlayback() {
        VodKind.entries.forEach { k -> if (_lists.value.getValue(k).selected == VOD_CONTINUE) loadItems(k) }
    }
}
