package de.iptvplayer.app.ui

import de.iptvplayer.app.PlaylistSource
import de.iptvplayer.app.player.intersectRange
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import androidx.core.net.toUri
import android.app.Application
import java.io.File
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import de.iptvplayer.app.IptvApp
import de.iptvplayer.core.Channel
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.Group
import de.iptvplayer.core.ImportSummary
import de.iptvplayer.core.LastPlayed
import de.iptvplayer.core.EpgSummary
import de.iptvplayer.core.NowNext
import de.iptvplayer.core.PlaylistEntry
import de.iptvplayer.core.PlaylistKind
import de.iptvplayer.core.PinOutcome
import de.iptvplayer.core.PlaylistStore
import de.iptvplayer.core.Programme
import kotlinx.coroutines.flow.first
import de.iptvplayer.core.StoreException
import de.iptvplayer.core.VodKind
import de.iptvplayer.core.checkPlaylistUrl
import de.iptvplayer.core.pinIsSet
import de.iptvplayer.core.pinLock
import de.iptvplayer.core.pinRemove
import de.iptvplayer.core.pinSet
import de.iptvplayer.core.pinUnlock
import de.iptvplayer.core.pinUnlocked
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UiState {
    data class Setup(
        val editing: PlaylistEntry? = null,

        val source: String = "",
        val error: String? = null,
        val busy: Boolean = false,

        val canCancel: Boolean = false,

        val others: List<PlaylistEntry> = emptyList(),
    ) : UiState
    data object Loading : UiState
    data class Ready(
        val summary: ImportSummary,
        val groups: List<Group>,

        val hidden: Set<String>,
        val warnings: List<String>,
        val favoritesCount: Int = 0,
        val recentCount: Int = 0,
    ) : UiState
}

const val FAVORITES_KEY = "\u0000fav"

const val RECENT_KEY = "\u0000recent"

fun groupKey(name: String?) = name ?: ""

private const val MAX_CHANNELS_PER_GROUP = 20_000u

private const val EPG_MAX_AGE_HOURS = 24

private const val MAX_HITS = 200u
private const val FIRST_ROWS = 20
private const val ROW_MARGIN = 12

private const val LIVE_MAX_AGE_HOURS = 24

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val iptv = app as IptvApp
    private val _state = MutableStateFlow<UiState>(UiState.Loading)
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()
    private var channelJob: Job? = null
    private var shownKey: String? = null

    val selectedGroupKey = MutableStateFlow<String?>(null)

    val phoneShowsChannels = MutableStateFlow(false)

    val settingsOpen = MutableStateFlow(false)

    val playingUrl = MutableStateFlow<String?>(null)

    fun rememberPlaying(groupKey: String, url: String) {
        selectedGroupKey.value = groupKey
        playingUrl.value = url
        phoneShowsChannels.value = true
    }

    val startupRefreshDone = kotlinx.coroutines.CompletableDeferred<Unit>()

    private val _resume = MutableStateFlow<LastPlayed?>(null)
    val resume: StateFlow<LastPlayed?> = _resume.asStateFlow()

    val resumeLastChannel = MutableStateFlow(false)

    fun toggleResumeLastChannel() {
        val next = !resumeLastChannel.value
        resumeLastChannel.value = next
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val st = iptv.playlistStore
                st.setPlayerSettings(st.playerSettings().copy(resumeLastChannel = next))
            }
        }
    }

    val standby = MutableStateFlow(iptv.standby)

    fun toggleStandby() {
        iptv.standby = !standby.value
        standby.value = iptv.standby
    }

    val pinIsSet = MutableStateFlow(false)

    val pinIsUnlocked = MutableStateFlow(false)

    private fun readPin() {
        pinIsSet.value = pinIsSet()
        pinIsUnlocked.value = pinUnlocked()
    }

    private suspend fun reloadLists() {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                Triple(iptv.playlistStore.groups(), iptv.playlistStore.favoritesCount().toInt(), iptv.playlistStore.recentCount().toInt())
            }.getOrNull()
        } ?: return
        _state.update { s -> if (s is UiState.Ready) s.copy(groups = loaded.first, favoritesCount = loaded.second, recentCount = loaded.third) else s }
        when (val key = selectedGroupKey.value) {
            null -> Unit
            FAVORITES_KEY -> selectGroup(null, favorites = true)
            RECENT_KEY -> selectGroup(null, recent = true)
            else -> selectGroup(key.ifEmpty { null })
        }
    }

    private suspend fun pinCall(block: () -> PinOutcome): PinOutcome {
        val outcome = withContext(Dispatchers.IO) { block() }
        withContext(Dispatchers.IO) { readPin() }
        if (outcome == PinOutcome.Ok) reloadLists()
        return outcome
    }

    suspend fun unlockPin(pin: String) = pinCall { pinUnlock(pin) }

    suspend fun setPin(pin: String, old: String?) = pinCall { pinSet(pin, old) }

    suspend fun removePin(pin: String) = pinCall { pinRemove(pin) }

    fun lockPin() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { pinLock(); readPin() }
            reloadLists()
        }
    }

    suspend fun protectedGroupKeys(): Set<String> =
        withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.protectedGroupNames().toSet() }.getOrDefault(emptySet()) }

    suspend fun vodCategoryGroups(kind: VodKind): List<Group> = withContext(Dispatchers.IO) {
        runCatching { iptv.playlistStore.vodCategories(kind).map { Group(it.name, it.count) } }.getOrDefault(emptyList())
    }

    suspend fun protectedVodCategories(kind: VodKind): Set<String> =
        withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.protectedVodCategories(kind).toSet() }.getOrDefault(emptySet()) }

    suspend fun setVodCategoryProtected(kind: VodKind, name: String, protect: Boolean): Boolean =
        withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.setVodCategoryProtected(kind, name, protect) }.getOrDefault(false) }

    suspend fun setGroupProtected(group: String?, protect: Boolean): Boolean =
        withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.setGroupProtected(group, protect) }.getOrDefault(false) }

    init {
        viewModelScope.launch(Dispatchers.IO) { readPin() }
        viewModelScope.launch(Dispatchers.IO) {
            resumeLastChannel.value = runCatching { iptv.playlistStore.playerSettings().resumeLastChannel }.getOrDefault(false)
        }
        viewModelScope.launch {
            try {
                val (saved, summary) = withContext(Dispatchers.IO) {
                    iptv.playlistUrl() to iptv.playlistStore.summary()
                }
                when {
                    saved != null && summary != null -> {
                        showReady(saved, summary, checkEpg = false)

                        viewModelScope.launch {
                            refreshLiveInBackground(saved)
                            refreshEpgIfStaleAndWait()
                            startupRefreshDone.complete(Unit)
                        }
                        _resume.value = withContext(Dispatchers.IO) {
                            if (iptv.playlistStore.playerSettings().resumeLastChannel) iptv.playlistStore.lastPlayed() else null
                        }
                    }
                    saved != null -> { load(saved); startupRefreshDone.complete(Unit) }
                    iptv.playlistSourceUnreadable() -> { _state.value = failedSetup("", str(R.string.credentials_unreadable)); startupRefreshDone.complete(Unit) }
                    else -> { _state.value = UiState.Setup(); startupRefreshDone.complete(Unit) }
                }
            } catch (e: CoreException) {
                startupRefreshDone.complete(Unit)
                _state.value = failedSetup("", e.message)
            }
            reloadPlaylists()
        }
    }

    private val _notice = MutableStateFlow<String?>(null)
    val notice: StateFlow<String?> = _notice.asStateFlow()

    fun clearNotice() { _notice.value = null }

    private fun loadFailed(source: String, message: String?, previous: UiState.Ready?) {
        _state.value = previous ?: failedSetup(source, message)
        if (previous != null) _notice.value = str(R.string.refresh_failed_list_kept, message.orEmpty())
    }

    fun load(source: String) {
        val previous = _state.value as? UiState.Ready
        _state.value = UiState.Loading
        viewModelScope.launch {
            try {
                val (summary, failed) = withContext(Dispatchers.IO) {
                    val failed = importAll(iptv.sources)
                    iptv.playlistStore.summary() to failed
                }
                if (summary == null) throw CoreException.Network(failed.firstOrNull().orEmpty())
                showReady(source, summary)
                if (failed.isNotEmpty()) _notice.value = str(R.string.refresh_failed_list_kept, failed.joinToString())
            } catch (e: CoreException) {
                loadFailed(source, e.message, previous)
            } catch (e: OutOfMemoryError) {
                loadFailed(source, str(R.string.not_enough_memory_for_this), previous)
            }
        }
    }

    private fun importAll(sources: List<PlaylistSource>): List<String> {
        if (sources.size == 1) {
            sources.first().url?.let { importSource(sources.first().store, it) }
            return emptyList()
        }
        return sources.mapNotNull { s ->
            val url = s.url ?: return@mapNotNull "${s.name}: ${str(R.string.credentials_unreadable)}"
            try { importSource(s.store, url); null } catch (e: CoreException) { "${s.name}: ${e.message}" }
        }
    }

    private fun importSource(store: PlaylistStore, source: String): ImportSummary {
        if (!source.startsWith("content://")) return store.importPlaylist(source)
        val pfd = runCatching { iptv.contentResolver.openFileDescriptor(source.toUri(), "r") }.getOrNull()
            ?: throw CoreException.Network(str(R.string.file_not_readable_please_choose))

        return store.importPlaylistFd(pfd.detachFd())
    }

    private fun failedSetup(source: String, error: String?): UiState.Setup {
        val active = iptv.playlists.active()
        return UiState.Setup(editing = active, source = source, error = error, others = iptv.playlists.list().filter { it.id != active?.id })
    }

    val playlists = MutableStateFlow<List<PlaylistEntry>>(emptyList())
    val activePlaylistId = MutableStateFlow<UInt?>(null)
    val showsAll = MutableStateFlow(false)

    val restart = MutableStateFlow(false)

    private var readyBeforeForm: UiState.Ready? = null

    private suspend fun reloadPlaylists() = withContext(Dispatchers.IO) {
        playlists.value = iptv.playlists.list()
        activePlaylistId.value = iptv.playlists.active()?.id
        showsAll.value = iptv.showAll && playlists.value.size > 1
    }

    fun openSourceForm(entry: PlaylistEntry?) {
        readyBeforeForm = _state.value as? UiState.Ready
        viewModelScope.launch {
            val source = entry?.let { withContext(Dispatchers.IO) { iptv.secureStore.loadPlaylistSource(it.id) } }.orEmpty()
            _state.value = UiState.Setup(editing = entry, source = source, canCancel = readyBeforeForm != null)
        }
    }

    fun cancelSourceForm() {
        readyBeforeForm?.let { _state.value = it }
        readyBeforeForm = null
    }

    fun submitSource(name: String, kind: PlaylistKind, source: String) {
        val form = _state.value as? UiState.Setup ?: return
        if (form.busy) return
        _state.value = form.copy(busy = true, error = null)
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                val reg = iptv.playlists
                val entry = form.editing ?: try { reg.add(name, kind) } catch (e: StoreException) { return@withContext e.message }
                try {
                    val open = iptv.sources.firstOrNull { it.id == entry.id }
                    if (open != null) importSource(open.store, source)

                    else PlaylistStore(File(iptv.dataDir(entry.id), "playlist.db").path).use { importSource(it, source) }
                    val old = form.editing?.let { iptv.secureStore.loadPlaylistSource(it.id) }
                    iptv.secureStore.savePlaylistSource(entry.id, source)

                    if (old != null && old != source) iptv.releaseFileIfUnused(old)
                    reg.update(entry.id, name, kind)
                    iptv.activate(entry.id)
                    null
                } catch (e: Exception) {
                    if (form.editing == null) iptv.deletePlaylist(entry.id)

                    iptv.releaseFileIfUnused(source)
                    when (e) {
                        is CoreException, is StoreException -> e.message
                        else -> str(R.string.error_while_loading, e.javaClass.simpleName)
                    }
                } catch (e: OutOfMemoryError) {
                    if (form.editing == null) iptv.deletePlaylist(entry.id)
                    str(R.string.not_enough_memory_for_this)
                }
            }
            if (error == null) restart.value = true else _state.value = form.copy(busy = false, error = error)
        }
    }

    fun switchPlaylist(id: UInt) {
        viewModelScope.launch(Dispatchers.IO) {
            iptv.playlists.setActive(id)
            iptv.setShowAll(false)
            restart.value = true
        }
    }

    fun showAllPlaylists(on: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            iptv.setShowAll(on)
            restart.value = true
        }
    }

    fun deletePlaylist(id: UInt) {
        viewModelScope.launch(Dispatchers.IO) {
            val wasActive = iptv.sources.any { it.id == id }
            runCatching { iptv.deletePlaylist(id) }
            if (wasActive) restart.value = true else reloadPlaylists()
        }
    }

    fun renamePlaylist(entry: PlaylistEntry, name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { iptv.rename(entry, name) }
            if (iptv.sources.size > 1) restart.value = true else reloadPlaylists()
        }
    }

    fun refresh() {
        val saved = iptv.playlistUrl() ?: return changePlaylist()
        load(saved)

        viewModelScope.launch {
            _state.first { it is UiState.Ready || it is UiState.Setup }
            if (_state.value is UiState.Ready) loadEpg()
        }
    }

    private suspend fun refreshLiveInBackground(url: String) {
        val summary = withContext(Dispatchers.IO) {
            val stale = iptv.sources.filter { s ->
                val last = runCatching { s.store.summary() }.getOrNull()
                last == null || ageHours(last.importedAtUnix) >= LIVE_MAX_AGE_HOURS
            }
            if (stale.isEmpty()) null else runCatching { importAll(stale); iptv.playlistStore.summary() }.getOrNull()
        }
        if (summary == null || _state.value !is UiState.Ready) return
        showReady(url, summary, keepChannels = true, checkEpg = false)
        when (val key = selectedGroupKey.value) {
            null -> Unit
            FAVORITES_KEY -> selectGroup(null, favorites = true)
            RECENT_KEY -> selectGroup(null, recent = true)
            else -> selectGroup(key.ifEmpty { null })
        }
    }

    private fun ageHours(unix: ULong): Long = (System.currentTimeMillis() / 1000 - unix.toLong()) / 3600

    private suspend fun showReady(url: String, summary: ImportSummary, keepChannels: Boolean = false, checkEpg: Boolean = true) {
        withContext(Dispatchers.IO) { readPin() }
        val (groups, hidden) = withContext(Dispatchers.IO) {
            iptv.playlistStore.groups() to iptv.groupVisibility.hiddenGroups().toSet()
        }
        val favorites = withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.favoritesCount().toInt() }.getOrDefault(0) }
        val recent = withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.recentCount().toInt() }.getOrDefault(0) }
        val insecure = withContext(Dispatchers.IO) { (iptv.sources.mapNotNull { it.url } + url).any { checkPlaylistUrl(it).insecure } }
        val warnings = buildList {
            if (insecure) add(str(R.string.unencrypted_connection_http_credentials_can))
            if (summary.truncated) add(str(R.string.more_than_live_channels_the, summary.liveChannels))
            if (summary.vodEntries > 0u) add(str(R.string.movies_series_skipped_they_come, summary.vodEntries))
            if (summary.skippedEntries > 0u) add(str(R.string.entries_skipped_separators_like_or, summary.skippedEntries))
        }
        if (!keepChannels) _channels.value = emptyList()
        _state.value = UiState.Ready(summary, groups, hidden, warnings, favorites, recent)
        if (checkEpg) refreshEpgIfStale()
    }

    data class EpgUi(val loading: Boolean = false, val error: String? = null, val summary: EpgSummary? = null)
    private val _epg = MutableStateFlow(EpgUi())
    val epg: StateFlow<EpgUi> = _epg.asStateFlow()

    private val _nowNext = MutableStateFlow<Map<String, NowNext>>(emptyMap())
    val nowNext: StateFlow<Map<String, NowNext>> = _nowNext.asStateFlow()
    private var epgJob: Job? = null

    private fun refreshEpgIfStale() {
        viewModelScope.launch { refreshEpgIfStaleAndWait() }
    }

    private suspend fun refreshEpgIfStaleAndWait() {
        val (s, stale) = withContext(Dispatchers.IO) {
            val stale = iptv.sources.filter { source ->
                val last = runCatching { source.store.epgSummary() }.getOrNull()
                last == null || ageHours(last.importedAtUnix) >= EPG_MAX_AGE_HOURS
            }
            runCatching { iptv.playlistStore.epgSummary() }.getOrNull() to stale
        }
        _epg.update { it.copy(summary = s) }
        if (stale.isNotEmpty()) {
            loadEpg(stale)
            epgJob?.join()
        }
    }

    private fun importEpg(sources: List<PlaylistSource>) {
        val errors = sources.mapNotNull { s ->
            val url = s.url ?: return@mapNotNull null
            try { s.store.importEpg(url, s.groups.hiddenGroups()); null } catch (e: CoreException) { e }
        }
        if (errors.isNotEmpty() && errors.size == iptv.sources.size) throw errors.first()
    }

    fun loadEpg(sources: List<PlaylistSource>? = null) {
        if (epgJob?.isActive == true) return
        epgJob = viewModelScope.launch {
            _epg.update { it.copy(loading = true, error = null) }
            try {
                val summary = withContext(Dispatchers.IO) {
                    importEpg(sources ?: iptv.sources)
                    iptv.playlistStore.epgSummary()
                }
                _epg.value = EpgUi(summary = summary ?: _epg.value.summary)
                updateNowNext(_channels.value)
            } catch (e: CoreException) {
                _epg.update { it.copy(loading = false, error = e.message) }
            }
        }
    }

    suspend fun epgSourceUrl(): String? =
        withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.epgSourceUrl() }.getOrNull() }

    fun setEpgSource(url: String?, done: (String?) -> Unit) {
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) {
                try { iptv.playlistStore.setEpgSourceUrl(url); null } catch (e: CoreException) { e.message ?: str(R.string.invalid_url) }
            }
            done(err)
        }
    }

    private var visibleRange = 0..FIRST_ROWS
    private var nowNextJob: Job? = null

    fun showRows(first: Int, last: Int) {
        visibleRange = (first - ROW_MARGIN)..(last + ROW_MARGIN)
        tickNowNext()
    }

    private suspend fun updateNowNext(channels: List<Channel>) {
        val rows = channels.slice(channels.indices.intersectRange(visibleRange.first, visibleRange.last))
        val ids = rows.mapNotNull { it.tvgId }.distinct()
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis() / 1000
        val list = withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.nowNext(ids, now) }.getOrDefault(emptyList()) }
        _nowNext.update { old -> old - ids.map { it.lowercase() }.toSet() + list.associateBy { it.tvgId.lowercase() } }
    }

    fun tickNowNext() {
        nowNextJob?.cancel()
        nowNextJob = viewModelScope.launch { updateNowNext(_channels.value) }
    }

    fun programmes(tvgId: String, from: Long, to: Long): List<Programme> =
        runCatching { iptv.playlistStore.programmes(tvgId, from, to) }.getOrDefault(emptyList())

    suspend fun searchChannels(query: String): List<Channel> {
        val hidden = (_state.value as? UiState.Ready)?.hidden.orEmpty().toList()
        return withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.searchChannels(query, hidden, MAX_HITS) }.getOrDefault(emptyList()) }
    }

    fun consumeResume() {
        _resume.value = null
    }

    fun refreshFavorites() {
        viewModelScope.launch {
            val (n, r) = withContext(Dispatchers.IO) {
                runCatching { iptv.playlistStore.favoritesCount().toInt() }.getOrDefault(0) to
                    runCatching { iptv.playlistStore.recentCount().toInt() }.getOrDefault(0)
            }
            _state.update { s -> if (s is UiState.Ready) s.copy(favoritesCount = n, recentCount = r) else s }
            if (selectedGroupKey.value == RECENT_KEY) selectGroup(null, recent = true)
        }
    }

    fun clearRecent() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.clearRecent() } }
            refreshFavorites()
        }
    }

    fun toggleFavorite(ch: Channel, done: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val now = withContext(Dispatchers.IO) {
                runCatching {
                    val p = iptv.playlistStore.channelPrefs(ch.url)
                    iptv.playlistStore.setChannelPrefs(ch.url, p.copy(favorite = !p.favorite))
                    !p.favorite
                }.getOrNull()
            } ?: return@launch
            refreshFavorites()
            if (selectedGroupKey.value == FAVORITES_KEY) selectGroup(null, favorites = true)
            done(now)
        }
    }

    suspend fun favoritesList(): List<Channel> =
        withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.favorites() }.getOrDefault(emptyList()) }

    fun saveFavorites(order: List<Channel>, removed: Set<String>) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    if (removed.isNotEmpty()) iptv.playlistStore.removeFavorites(removed.toList())
                    iptv.playlistStore.reorderFavorites(order.map { it.url }.filter { it !in removed })
                }
            }
            refreshFavorites()
            if (selectedGroupKey.value == FAVORITES_KEY) selectGroup(null, favorites = true)
        }
    }

    fun selectGroup(group: String?, favorites: Boolean = false, recent: Boolean = false) {
        channelJob?.cancel()
        val shown = if (favorites) FAVORITES_KEY else if (recent) RECENT_KEY else groupKey(group)
        if (shown != shownKey) {
            shownKey = shown
            visibleRange = 0..FIRST_ROWS
            _channels.value = emptyList()
            _nowNext.value = emptyMap()
        }
        channelJob = viewModelScope.launch {
            _channels.value = try {
                withContext(Dispatchers.IO) {
                    if (favorites) iptv.playlistStore.favorites()
                    else if (recent) iptv.playlistStore.recentChannels()
                    else iptv.playlistStore.channels(group, 0u, MAX_CHANNELS_PER_GROUP)
                }
            } catch (e: CoreException) {
                emptyList()
            }
            updateNowNext(_channels.value)
        }
    }

    fun changePlaylist() = openSourceForm(iptv.playlists.active())

    fun saveGroupOrder(order: List<String>) {
        viewModelScope.launch {
            val groups = withContext(Dispatchers.IO) {
                runCatching { iptv.playlistStore.setGroupOrder(order); iptv.playlistStore.groups() }.getOrNull()
            } ?: return@launch
            _state.update { s -> if (s is UiState.Ready) s.copy(groups = groups) else s }
        }
    }

    fun setGroupsHidden(groups: List<String?>, hidden: Boolean) {
        if (groups.isEmpty()) return
        val keys = groups.map(::groupKey).toSet()
        _state.update { s -> if (s is UiState.Ready) s.copy(hidden = if (hidden) s.hidden + keys else s.hidden - keys) else s }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                iptv.groupVisibility.setHiddenMany(groups, hidden)
            } catch (e: StoreException) {
                _state.update { s -> if (s is UiState.Ready) s.copy(hidden = iptv.groupVisibility.hiddenGroups().toSet()) else s }
            }
        }
    }
}
