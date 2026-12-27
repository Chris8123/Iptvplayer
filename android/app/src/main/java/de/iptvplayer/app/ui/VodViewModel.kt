package de.iptvplayer.app.ui

import de.iptvplayer.app.PlaylistSource
import de.iptvplayer.core.LibraryVisibility
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.iptvplayer.app.IptvApp
import de.iptvplayer.core.CoreException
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import androidx.annotation.StringRes
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class Section(@StringRes private val titleRes: Int) {
    LIVE(R.string.live_tv_2), MOVIES(R.string.movies), SERIES(R.string.series), MEDIA(R.string.media_tab);

    val title: String get() = str(titleRes)
}

fun Section.kind(): VodKind? = when (this) {
    Section.MOVIES -> VodKind.MOVIE
    Section.SERIES -> VodKind.SERIES
    Section.LIVE, Section.MEDIA -> null
}

const val VOD_CONTINUE = "\u0000continue"
const val VOD_FAVORITES = "\u0000fav"
const val VOD_ALL = "\u0000all"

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
    val more: Boolean = false,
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

    private val _section = MutableStateFlow(Section.LIVE)
    val section: StateFlow<Section> = _section.asStateFlow()
    private val _detail = MutableStateFlow<VodItem?>(null)
    val detail: StateFlow<VodItem?> = _detail.asStateFlow()
    fun showSection(s: Section) { _section.value = s; _detail.value = null }
    fun showDetail(item: VodItem?) { _detail.value = item }

    private var importJob: Job? = null
    private val itemsJobs = mutableMapOf<VodKind, Job>()

    fun visibility(kind: VodKind): LibraryVisibility = if (kind == VodKind.MOVIE) iptv.movieVisibility else iptv.seriesVisibility

    private fun update(kind: VodKind, change: (VodListState) -> VodListState) =
        _lists.update { it + (kind to change(it.getValue(kind))) }

    fun open(kind: VodKind) {
        viewModelScope.launch {
            refreshIfStale()
            reloadCategories(kind)
        }
    }

    fun onPinLocked() {
        _detail.value = null
        VodKind.entries.filter { _lists.value.getValue(it).categories.isNotEmpty() }.forEach { kind ->
            update(kind) { it.copy(selected = VOD_ALL, items = emptyList(), resume = emptyList()) }
            viewModelScope.launch { reloadCategories(kind) }
        }
    }

    fun checkOnStart() {
        viewModelScope.launch { refreshIfStale() }
    }

    private suspend fun refreshIfStale() {
        if (_import.value.checked) return
        _import.update { it.copy(checked = true) }
        val s = withContext(Dispatchers.IO) { runCatching { store.vodSummary() }.getOrNull() }
        _import.update { it.copy(summary = s) }
        val stale = withContext(Dispatchers.IO) { iptv.sources.filter(::isStale) }
        if (stale.isNotEmpty()) refresh(stale)
    }

    private fun isStale(source: PlaylistSource): Boolean {
        val s = runCatching { source.store.vodSummary() }.getOrNull() ?: return true
        val ageH = (System.currentTimeMillis() / 1000 - s.importedAtUnix.toLong()) / 3600
        return ageH >= VOD_MAX_AGE_HOURS || s.movies == 0u || s.series == 0u
    }

    private fun importAll(sources: List<PlaylistSource>) {
        val errors = sources.mapNotNull { source ->
            val url = source.url ?: return@mapNotNull null
            try { source.store.importVod(url); null } catch (e: CoreException) { e }
        }
        if (errors.isNotEmpty() && errors.size == iptv.sources.size) throw errors.first()
    }

    fun refresh(sources: List<PlaylistSource> = iptv.sources) {
        if (importJob?.isActive == true) return
        importJob = viewModelScope.launch {
            _import.update { it.copy(loading = true, error = null) }
            try {
                val s = withContext(Dispatchers.IO) {
                    importAll(sources)
                    store.vodSummary()
                }
                _import.update { it.copy(loading = false, summary = s ?: it.summary) }
                VodKind.entries.forEach { reloadCategories(it) }
            } catch (e: CancellationException) {
                _import.update { it.copy(loading = false) }
                throw e
            } catch (e: CoreException) {
                _import.update { it.copy(loading = false, error = e.message) }
            } catch (e: Exception) {
                _import.update { it.copy(loading = false, error = e.message ?: e.javaClass.simpleName) }
            } catch (e: OutOfMemoryError) {
                _import.update { it.copy(loading = false, error = str(R.string.vod_reload_failed_memory)) }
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

    fun select(kind: VodKind, key: String) {
        update(kind) { it.copy(selected = key, query = "", loadingItems = true) }
        loadItems(kind)
    }

    fun setSort(kind: VodKind, sort: VodSort) {
        update(kind) { it.copy(sort = sort, loadingItems = true) }
        viewModelScope.launch(Dispatchers.IO) { runCatching { store.setVodSort(kind, sort) } }
        loadItems(kind)
    }

    fun search(kind: VodKind, query: String) {
        update(kind) { it.copy(query = query, loadingItems = true) }
        loadItems(kind, debounce = true)
    }

    private fun loadItems(kind: VodKind, debounce: Boolean = false) {
        itemsJobs[kind]?.cancel()
        itemsJobs[kind] = viewModelScope.launch {
            if (debounce) delay(250)
            val st = _lists.value.getValue(kind)
            val hidden = st.hidden.toList()
            val (items, resume) = withContext(Dispatchers.IO) {
                runCatching {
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
            val paged = st.query.isBlank() && st.selected != VOD_CONTINUE && st.selected != VOD_FAVORITES
            update(kind) { it.copy(items = items, resume = resume, loadingItems = false, more = paged && items.size == PAGE.toInt()) }
        }
    }

    fun loadMore(kind: VodKind) {
        val st = _lists.value.getValue(kind)
        if (!st.more || st.loadingItems) return
        update(kind) { it.copy(more = false) }
        itemsJobs[kind]?.cancel()
        itemsJobs[kind] = viewModelScope.launch {
            val next = withContext(Dispatchers.IO) {
                runCatching {
                    if (st.selected == VOD_ALL) store.vodItems(kind, null, st.hidden.toList(), st.sort, st.items.size.toUInt(), PAGE)
                    else store.vodItems(kind, st.selected, emptyList(), st.sort, st.items.size.toUInt(), PAGE)
                }.getOrDefault(emptyList())
            }
            val known = st.items.mapTo(HashSet()) { it.id }
            update(kind) { it.copy(items = st.items + next.filter { n -> known.add(n.id) }, more = next.size == PAGE.toInt()) }
        }
    }

    fun setHidden(kind: VodKind, names: List<String?>, hidden: Boolean) {
        if (names.isEmpty()) return
        val keys = names.map(::groupKey).toSet()
        update(kind) { it.copy(hidden = if (hidden) it.hidden + keys else it.hidden - keys) }
        loadItems(kind, debounce = true)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                visibility(kind).setHiddenMany(names, hidden)
            } catch (e: StoreException) {
                update(kind) { it.copy(hidden = visibility(kind).hiddenGroups().toSet()) }
            }
        }
    }

    suspend fun movieDetails(id: String): Result<MovieDetails> = withContext(Dispatchers.IO) {
        runCatching { store.movieDetails(id, iptv.originOf(id).second.orEmpty()) }
    }

    suspend fun seriesDetails(id: String): Result<SeriesDetails> = withContext(Dispatchers.IO) {
        runCatching { store.seriesDetails(id, iptv.originOf(id).second.orEmpty()) }
    }

    suspend fun isFavorite(item: VodItem): Boolean =
        withContext(Dispatchers.IO) { runCatching { store.vodIsFavorite(item.kind, item.id) }.getOrDefault(false) }

    fun setFavorite(item: VodItem, favorite: Boolean) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { store.vodSetFavorite(item, favorite) } }
            if (_lists.value.getValue(item.kind).selected == VOD_FAVORITES) loadItems(item.kind)
        }
    }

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

    fun afterPlayback() {
        VodKind.entries.forEach { k -> if (_lists.value.getValue(k).selected == VOD_CONTINUE) loadItems(k) }
    }
}
