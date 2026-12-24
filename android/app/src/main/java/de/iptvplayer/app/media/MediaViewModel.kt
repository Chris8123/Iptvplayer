package de.iptvplayer.app.media

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.MediaEntry
import de.iptvplayer.core.MediaKind
import de.iptvplayer.core.MediaLibrary
import de.iptvplayer.core.MediaProgress
import de.iptvplayer.core.MediaRef
import de.iptvplayer.core.MediaSort
import de.iptvplayer.core.SmbTarget
import de.iptvplayer.core.mediaSort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class Crumb(val label: String, val locator: String, val focusIndex: Int = 0)

data class BrowserState(
    val sourceId: String? = null,
    val crumbs: List<Crumb> = emptyList(),
    val entries: List<MediaNode> = emptyList(),
    val loading: Boolean = false,
    val error: String? = null,
    val sort: MediaSort = MediaSort.NAME_ASC,
    val grid: Boolean = true,
)

class QueueItem(val sourceId: String, val node: MediaNode) {
    val key: String get() = "$sourceId|${node.locator}"
}

sealed interface Active {
    class Viewer(val sourceId: String, val images: List<MediaNode>, val index: Int) : Active
    class Player(val queue: List<QueueItem>, val index: Int, val siblings: List<MediaNode>) : Active
}

class MediaViewModel(app: Application) : AndroidViewModel(app) {
    private val iptv = app as IptvApp
    private val prefs = app.getSharedPreferences("media", Context.MODE_PRIVATE)

    val library: MediaLibrary by lazy { MediaLibrary(File(app.filesDir, "media.db").path) }

    private val _sources = MutableStateFlow<List<MediaSourceDef>>(emptyList())
    val sources: StateFlow<List<MediaSourceDef>> = _sources.asStateFlow()
    private val sourcesLoaded = viewModelScope.launch(Dispatchers.IO) {
        _sources.value = MediaSourceDef.parseList(iptv.secureStore.loadMediaSources())
    }

    private val _browser = MutableStateFlow(
        BrowserState(
            sort = runCatching { MediaSort.valueOf(prefs.getString("sort", "") ?: "") }.getOrDefault(MediaSort.NAME_ASC),
            grid = prefs.getBoolean("grid", true),
        ),
    )
    val browser: StateFlow<BrowserState> = _browser.asStateFlow()

    private val _active = MutableStateFlow<Active?>(null)
    val active: StateFlow<Active?> = _active.asStateFlow()

    private val _recent = MutableStateFlow<List<MediaProgress>>(emptyList())
    val recent: StateFlow<List<MediaProgress>> = _recent.asStateFlow()

    private val _playlists = MutableStateFlow<List<de.iptvplayer.core.MediaPlaylist>>(emptyList())
    val playlists: StateFlow<List<de.iptvplayer.core.MediaPlaylist>> = _playlists.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    private val backends = HashMap<String, MediaBackend>()
    private var listJob: Job? = null

    fun backend(id: String): MediaBackend? = synchronized(backends) {
        backends[id] ?: _sources.value.firstOrNull { it.id == id }?.let { createBackend(getApplication(), it).also { b -> backends[id] = b } }
    }

    fun source(id: String?): MediaSourceDef? = _sources.value.firstOrNull { it.id == id }

    fun notify(msg: String?) { _notice.value = msg }

    fun refreshHome() {
        viewModelScope.launch {
            val (r, p) = withContext(Dispatchers.IO) { runCatching { library.recent(30u) to library.playlists() }.getOrDefault(emptyList<MediaProgress>() to emptyList()) }
            _recent.value = r
            _playlists.value = p
        }
    }

    private fun persistSources(list: List<MediaSourceDef>) {
        iptv.secureStore.saveMediaSources(if (list.isEmpty()) null else MediaSourceDef.toJson(list))
        _sources.value = list
    }

    fun addSource(def: MediaSourceDef) {
        viewModelScope.launch {
            sourcesLoaded.join()
            persistSources((_sources.value.filter { it.id != def.id } + def).take(MediaSourceDef.MAX_SOURCES))
            synchronized(backends) { backends.remove(def.id)?.release() }
        }
    }

    fun removeSource(id: String) {
        synchronized(backends) { backends.remove(id)?.release() }
        persistSources(_sources.value.filter { it.id != id })
        viewModelScope.launch(Dispatchers.IO) { runCatching { library.forgetSource(id) }; refreshHome() }
        if (_browser.value.sourceId == id) closeSource()
    }

    fun openSource(id: String) {
        val b = backend(id) ?: return
        val def = b.def
        _browser.update { it.copy(sourceId = id, crumbs = listOf(Crumb(def.name, b.rootLocator())), entries = emptyList(), error = null) }
        load()
    }

    fun closeSource() {
        listJob?.cancel()
        _browser.update { it.copy(sourceId = null, crumbs = emptyList(), entries = emptyList(), loading = false, error = null) }
        MediaThumbs.clear()
        refreshHome()
    }

    private fun load() {
        val st = _browser.value
        val b = st.sourceId?.let(::backend) ?: return
        val locator = st.crumbs.lastOrNull()?.locator ?: return
        listJob?.cancel()
        _browser.update { it.copy(loading = true, error = null) }
        listJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { sorted(b.list(locator), _browser.value.sort) } }
            result.fold(
                { list -> _browser.update { it.copy(entries = list, loading = false) } },
                { e -> _browser.update { it.copy(entries = emptyList(), loading = false, error = describe(e)) } },
            )
        }
    }

    fun reload() = load()

    private fun sorted(list: List<MediaNode>, sort: MediaSort): List<MediaNode> {
        val byName = list.associateBy { it.name }
        val entries = list.map { MediaEntry(it.name, it.size.toULong(), (it.modified / 1000).toULong(), it.kind) }
        return mediaSort(entries, sort).mapNotNull { byName[it.name] }
    }

    fun setSort(s: MediaSort) {
        prefs.edit().putString("sort", s.name).apply()
        _browser.update { it.copy(sort = s, entries = sorted(it.entries, s)) }
    }

    fun toggleGrid() {
        val g = !_browser.value.grid
        prefs.edit().putBoolean("grid", g).apply()
        _browser.update { it.copy(grid = g) }
    }

    fun openFolder(node: MediaNode, focusIndex: Int) {
        _browser.update {
            val crumbs = it.crumbs.toMutableList()
            if (crumbs.isNotEmpty()) crumbs[crumbs.lastIndex] = Crumb(crumbs.last().label, crumbs.last().locator, focusIndex)
            crumbs += Crumb(node.name, node.locator)
            it.copy(crumbs = crumbs, entries = emptyList())
        }
        load()
    }

    fun up(): Boolean {
        val st = _browser.value
        if (st.sourceId == null) return false
        if (st.crumbs.size <= 1) { closeSource(); return true }
        _browser.update { it.copy(crumbs = it.crumbs.dropLast(1), entries = emptyList()) }
        load()
        return true
    }

    fun goTo(index: Int) {
        _browser.update { if (index in 0 until it.crumbs.size - 1) it.copy(crumbs = it.crumbs.take(index + 1), entries = emptyList()) else it }
        load()
    }

    fun openNode(node: MediaNode, index: Int) {
        val st = _browser.value
        val sid = st.sourceId ?: return
        if (node.kind != MediaKind.FOLDER) {
            _browser.update {
                val c = it.crumbs.toMutableList()
                if (c.isNotEmpty()) c[c.lastIndex] = Crumb(c.last().label, c.last().locator, index)
                it.copy(crumbs = c)
            }
        }
        when (node.kind) {
            MediaKind.FOLDER -> openFolder(node, index)
            MediaKind.IMAGE -> {
                val imgs = st.entries.filter { it.kind == MediaKind.IMAGE }
                _active.value = Active.Viewer(sid, imgs, imgs.indexOfFirst { it.locator == node.locator }.coerceAtLeast(0))
            }
            MediaKind.VIDEO, MediaKind.AUDIO -> {
                val same = st.entries.filter { it.kind == node.kind }
                playQueue(same.map { QueueItem(sid, it) }, same.indexOfFirst { it.locator == node.locator }.coerceAtLeast(0), st.entries)
            }
            else -> Unit
        }
    }

    fun playAllHere() {
        val st = _browser.value
        val sid = st.sourceId ?: return
        val items = st.entries.filter { it.kind == MediaKind.VIDEO || it.kind == MediaKind.AUDIO }
        if (items.isNotEmpty()) playQueue(items.map { QueueItem(sid, it) }, 0, st.entries)
    }

    fun slideshowHere() {
        val st = _browser.value
        val sid = st.sourceId ?: return
        val imgs = st.entries.filter { it.kind == MediaKind.IMAGE }
        if (imgs.isNotEmpty()) _active.value = Active.Viewer(sid, imgs, 0)
    }

    fun playQueue(queue: List<QueueItem>, index: Int, siblings: List<MediaNode>) {
        if (queue.isEmpty()) return
        _active.value = Active.Player(queue.take(MAX_QUEUE), index.coerceIn(0, queue.size - 1), siblings)
    }

    fun openRef(ref: MediaRef) {
        if (backend(ref.source) == null) { notify("missing"); return }
        val node = MediaNode(ref.name, ref.kind, 0, 0, ref.path)
        when (ref.kind) {
            MediaKind.IMAGE -> _active.value = Active.Viewer(ref.source, listOf(node), 0)
            MediaKind.VIDEO, MediaKind.AUDIO -> playQueue(listOf(QueueItem(ref.source, node)), 0, emptyList())
            else -> Unit
        }
    }

    fun playPlaylist(id: Long, shuffle: Boolean) {
        viewModelScope.launch {
            val items = withContext(Dispatchers.IO) { runCatching { library.playlistItems(id) }.getOrDefault(emptyList()) }
                .filter { backend(it.source) != null }
                .map { QueueItem(it.source, MediaNode(it.name, it.kind, 0, 0, it.path)) }
            if (items.isNotEmpty()) playQueue(if (shuffle) items.shuffled() else items, 0, emptyList())
        }
    }

    fun close() {
        _active.value = null
        refreshHome()
    }

    fun savePosition(item: QueueItem, positionMs: Long, durationMs: Long) {
        val ref = MediaRef(item.sourceId, item.node.locator, item.node.name, item.node.kind)
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { library.savePosition(ref, positionMs.coerceAtLeast(0).toULong(), durationMs.coerceAtLeast(0).toULong(), (System.currentTimeMillis() / 1000).toULong()) }
        }
    }

    suspend fun resumePosition(item: QueueItem): Long = withContext(Dispatchers.IO) {
        runCatching { library.position(item.sourceId, item.node.locator)?.toLong() }.getOrNull() ?: 0L
    }

    fun savePlaylist(name: String, items: List<QueueItem>, onDone: (Boolean) -> Unit) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { library.playlistCreate(name, items.map { MediaRef(it.sourceId, it.node.locator, it.node.name, it.node.kind) }) }.isSuccess
            }
            refreshHome()
            onDone(ok)
        }
    }

    fun deletePlaylist(id: Long) {
        viewModelScope.launch(Dispatchers.IO) { runCatching { library.playlistDelete(id) }; refreshHome() }
    }

    fun clearHistory() {
        viewModelScope.launch(Dispatchers.IO) { runCatching { library.clearHistory() }; refreshHome() }
    }

    suspend fun testSmb(target: SmbTarget) = withContext(Dispatchers.IO) {
        val b = de.iptvplayer.core.SmbBrowser.connect(target)
        try { b.list("") } finally { b.destroy() }
    }

    fun describe(e: Throwable): String = when (e) {
        is CoreException -> e.message ?: str(R.string.media_error_generic)
        is SecurityException -> str(R.string.media_permission_denied)
        else -> str(R.string.media_error_generic) + " (" + e.javaClass.simpleName + (e.message?.let { ": " + it.take(100) } ?: "") + ")"
    }

    override fun onCleared() {
        synchronized(backends) { backends.values.forEach { it.release() }; backends.clear() }
    }

    companion object {
        const val MAX_QUEUE = 5000
    }
}
