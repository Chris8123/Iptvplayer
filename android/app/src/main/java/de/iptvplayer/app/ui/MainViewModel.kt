package de.iptvplayer.app.ui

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
import de.iptvplayer.core.PlaylistStore
import de.iptvplayer.core.Programme
import kotlinx.coroutines.flow.first
import de.iptvplayer.core.StoreException
import de.iptvplayer.core.checkPlaylistUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface UiState {
    /** Quelle einrichten/ändern. `editing == null` = neue Playlist anlegen. */
    data class Setup(
        val editing: PlaylistEntry? = null,
        /** Gespeicherte Quelle zum Vorbelegen (URL bzw. Datei). */
        val source: String = "",
        val error: String? = null,
        val busy: Boolean = false,
        /** Zurück zur Senderliste möglich (aus den Einstellungen geöffnet). */
        val canCancel: Boolean = false,
        /** Andere Playlists zum Wechseln, wenn die aktive nicht lädt. */
        val others: List<PlaylistEntry> = emptyList(),
    ) : UiState
    data object Loading : UiState
    data class Ready(
        val summary: ImportSummary,
        val groups: List<Group>,
        /** Ausgeblendete Gruppen; `""` steht für „Ohne Gruppe“. */
        val hidden: Set<String>,
        val warnings: List<String>,
        val favoritesCount: Int = 0,
        val recentCount: Int = 0,
    ) : UiState
}

/** Auswahl-Schlüssel der Favoriten (kein gültiger Gruppenname, Steuerzeichen werden beim Import entfernt). */
const val FAVORITES_KEY = "\u0000fav"
/** Auswahl-Schlüssel von „Zuletzt gesehen“. */
const val RECENT_KEY = "\u0000recent"

/** Schlüssel für die Gruppen-Sichtbarkeit (`null` = ohne Gruppe). */
fun groupKey(name: String?) = name ?: ""

/** Sender einer Gruppe werden seitenweise aus der Datenbank geholt; das ist die Obergrenze pro Gruppe. */
private const val MAX_CHANNELS_PER_GROUP = 20_000u
/** Programmführer automatisch neu laden, wenn älter. */
private const val EPG_MAX_AGE_HOURS = 24
/** Senderliste beim Start im Hintergrund neu laden, wenn der letzte Import älter ist. */
private const val LIVE_MAX_AGE_HOURS = 24

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val iptv = app as IptvApp
    private val _state = MutableStateFlow<UiState>(UiState.Loading)
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _channels = MutableStateFlow<List<Channel>>(emptyList())
    val channels: StateFlow<List<Channel>> = _channels.asStateFlow()
    private var channelJob: Job? = null

    /** Ausgewählte Gruppe in der Übersicht (überlebt das Öffnen des Players). */
    val selectedGroupKey = MutableStateFlow<String?>(null)
    /** Handy: Senderliste statt Gruppenliste zeigen. */
    val phoneShowsChannels = MutableStateFlow(false)
    /** Einstellungen (Playlist, Gruppen, Favoriten, EPG, Filme/Serien) geöffnet. */
    val settingsOpen = MutableStateFlow(false)
    /** Zuletzt im Player gelaufener Sender (wird in der Übersicht markiert und fokussiert). */
    val playingUrl = MutableStateFlow<String?>(null)

    /** Nach dem Schließen des Players: Gruppe und Sender in der Übersicht merken. */
    fun rememberPlaying(groupKey: String, url: String) {
        selectedGroupKey.value = groupKey
        playingUrl.value = url
        phoneShowsChannels.value = true
    }

    /** Erfüllt, sobald die Start-Aktualisierung (Senderliste, EPG) fertig ist; danach Filme/Serien. */
    val startupRefreshDone = kotlinx.coroutines.CompletableDeferred<Unit>()

    /** Beim Start fortzusetzender Sender (Einstellung „Beim Start letzten Sender“). */
    private val _resume = MutableStateFlow<LastPlayed?>(null)
    val resume: StateFlow<LastPlayed?> = _resume.asStateFlow()

    /** Einstellung „Beim Start letzten Sender abspielen“ (gespeichert in den Player-Einstellungen). */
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

    init {
        viewModelScope.launch(Dispatchers.IO) {
            resumeLastChannel.value = runCatching { iptv.playlistStore.playerSettings().resumeLastChannel }.getOrDefault(false)
        }
        viewModelScope.launch {
            try {
                val (saved, summary) = withContext(Dispatchers.IO) {
                    iptv.playlistUrl() to iptv.playlistStore.summary()
                }
                when {
                    // Gespeicherte Liste sofort anzeigen, kein Download beim Start.
                    saved != null && summary != null -> {
                        showReady(saved, summary, checkEpg = false)
                        // Beim Start nacheinander im Hintergrund: Senderliste, dann EPG (je nur, wenn älter als 24 h).
                        viewModelScope.launch {
                            if (ageHours(summary.importedAtUnix) >= LIVE_MAX_AGE_HOURS) refreshLiveInBackground(saved)
                            refreshEpgIfStaleAndWait(saved)
                            startupRefreshDone.complete(Unit)
                        }
                        _resume.value = withContext(Dispatchers.IO) {
                            if (iptv.playlistStore.playerSettings().resumeLastChannel) iptv.playlistStore.lastPlayed() else null
                        }
                    }
                    saved != null -> { load(saved); startupRefreshDone.complete(Unit) }
                    else -> { _state.value = UiState.Setup(); startupRefreshDone.complete(Unit) }
                }
            } catch (e: CoreException) {
                startupRefreshDone.complete(Unit)
                _state.value = failedSetup("", e.message)
            }
            reloadPlaylists()
        }
    }

    /** Quelle der aktiven Playlist laden (Start ohne gespeicherte Daten, Aktualisieren). */
    fun load(source: String) {
        _state.value = UiState.Loading
        viewModelScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) { importSource(iptv.playlistStore, source) }
                showReady(source, summary)
            } catch (e: CoreException) {
                _state.value = failedSetup(source, e.message)
            } catch (e: OutOfMemoryError) {
                _state.value = failedSetup(source, "Zu wenig Arbeitsspeicher für diese Playlist.")
            }
        }
    }

    /** Import aus einer URL (M3U/Xtream) oder einer gewählten Datei (`content://`). Blockiert. */
    private fun importSource(store: PlaylistStore, source: String): ImportSummary {
        if (!source.startsWith("content://")) return store.importPlaylist(source)
        val pfd = runCatching { iptv.contentResolver.openFileDescriptor(source.toUri(), "r") }.getOrNull()
            ?: throw CoreException.Network("Datei nicht lesbar – bitte erneut auswählen (Speicher/USB eingesteckt?)")
        // Der Rust-Kern übernimmt den Deskriptor und schließt ihn.
        return store.importPlaylistFd(pfd.detachFd())
    }

    private fun failedSetup(source: String, error: String?): UiState.Setup {
        val active = iptv.playlists.active()
        return UiState.Setup(editing = active, source = source, error = error, others = iptv.playlists.list().filter { it.id != active?.id })
    }

    // --- Mehrere Playlists ---

    /** Alle Playlists und die aktive (für Einstellungen → Playlist). */
    val playlists = MutableStateFlow<List<PlaylistEntry>>(emptyList())
    val activePlaylistId = MutableStateFlow<UInt?>(null)

    /** Oberfläche neu starten (nach Wechsel/Anlegen/Löschen einer Playlist). */
    val restart = MutableStateFlow(false)

    private var readyBeforeForm: UiState.Ready? = null

    private suspend fun reloadPlaylists() = withContext(Dispatchers.IO) {
        playlists.value = iptv.playlists.list()
        activePlaylistId.value = iptv.playlists.active()?.id
    }

    /** Formular „Playlist hinzufügen“ bzw. „Quelle ändern“ (`entry`) öffnen. */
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

    /**
     * Quelle prüfen und laden. Erst nach erfolgreichem Import wird gespeichert und die
     * Playlist aktiv; bei einem Fehler bleibt alles wie vorher (neue Playlist wird verworfen).
     */
    fun submitSource(name: String, kind: PlaylistKind, source: String) {
        val form = _state.value as? UiState.Setup ?: return
        if (form.busy) return
        _state.value = form.copy(busy = true, error = null)
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                val reg = iptv.playlists
                val entry = form.editing ?: try { reg.add(name, kind) } catch (e: StoreException) { return@withContext e.message }
                try {
                    if (reg.active()?.id == entry.id) importSource(iptv.playlistStore, source)
                    // Nicht aktive Playlist: eigene Verbindungen, danach sofort schließen.
                    else PlaylistStore(File(iptv.dataDir(entry.id), "playlist.db").path).use { importSource(it, source) }
                    val old = form.editing?.let { iptv.secureStore.loadPlaylistSource(it.id) }
                    iptv.secureStore.savePlaylistSource(entry.id, source)
                    // Andere Datei gewählt: Lesezugriff auf die alte freigeben.
                    if (old != null && old != source) iptv.releaseFileIfUnused(old)
                    reg.update(entry.id, name, kind)
                    iptv.activate(entry.id)
                    null
                } catch (e: Exception) {
                    if (form.editing == null) iptv.deletePlaylist(entry.id)
                    // Neu gewählte Datei, die keine Playlist nutzt: Zugriff wieder abgeben.
                    iptv.releaseFileIfUnused(source)
                    when (e) {
                        is CoreException, is StoreException -> e.message
                        else -> "Fehler beim Laden: ${e.javaClass.simpleName}"
                    }
                } catch (e: OutOfMemoryError) {
                    if (form.editing == null) iptv.deletePlaylist(entry.id)
                    "Zu wenig Arbeitsspeicher für diese Playlist."
                }
            }
            if (error == null) restart.value = true else _state.value = form.copy(busy = false, error = error)
        }
    }

    fun switchPlaylist(id: UInt) {
        viewModelScope.launch(Dispatchers.IO) {
            iptv.activate(id)
            restart.value = true
        }
    }

    /** Löscht die Playlist samt Daten. War sie aktiv, startet die Oberfläche mit der nächsten neu. */
    fun deletePlaylist(id: UInt) {
        viewModelScope.launch(Dispatchers.IO) {
            val wasActive = iptv.playlists.active()?.id == id
            runCatching { iptv.deletePlaylist(id) }
            if (wasActive) restart.value = true else reloadPlaylists()
        }
    }

    fun renamePlaylist(entry: PlaylistEntry, name: String) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { iptv.playlists.update(entry.id, name, entry.kind) }
            reloadPlaylists()
        }
    }

    /** Playlist neu vom Anbieter laden. */
    fun refresh() {
        val saved = iptv.playlistUrl() ?: return changePlaylist()
        load(saved)
        // Nach dem Neuladen auch den Programmführer erneuern.
        viewModelScope.launch {
            _state.first { it is UiState.Ready || it is UiState.Setup }
            if (_state.value is UiState.Ready) loadEpg(saved)
        }
    }

    /**
     * Senderliste im Hintergrund neu laden: Die Übersicht bleibt bedienbar (der Rust-Kern
     * importiert in eine Zwischen-Datenbank), danach werden Gruppen und die gewählte Gruppe
     * still ersetzt. Fehler (z. B. offline) lassen den alten Stand stehen.
     */
    private suspend fun refreshLiveInBackground(url: String) {
        val summary = withContext(Dispatchers.IO) { runCatching { importSource(iptv.playlistStore, url) }.getOrNull() }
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
        val (groups, hidden) = withContext(Dispatchers.IO) {
            iptv.playlistStore.groups() to iptv.groupVisibility.hiddenGroups().toSet()
        }
        val favorites = withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.favorites().size }.getOrDefault(0) }
        val recent = withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.recentChannels().size }.getOrDefault(0) }
        val warnings = buildList {
            if (checkPlaylistUrl(url).insecure) add("Unverschlüsselte Verbindung (http): Zugangsdaten sind im Netzwerk mitlesbar.")
            if (summary.truncated) add("Mehr als ${summary.liveChannels} Live-Sender – die Liste wurde gekürzt.")
            if (summary.vodEntries > 0u) add("${summary.vodEntries} Filme/Serien übersprungen – sie kommen mit dem VOD-Bereich.")
            if (summary.skippedEntries > 0u) add("${summary.skippedEntries} Einträge übersprungen (Trenner wie „#####“ oder ungültig).")
        }
        if (!keepChannels) _channels.value = emptyList()
        _state.value = UiState.Ready(summary, groups, hidden, warnings, favorites, recent)
        if (checkEpg) refreshEpgIfStale(url)
    }

    // --- Programmführer (EPG) ---

    /** EPG-Status für die Kopfzeile: lädt gerade / Fehlermeldung. */
    data class EpgUi(val loading: Boolean = false, val error: String? = null, val summary: EpgSummary? = null)
    private val _epg = MutableStateFlow(EpgUi())
    val epg: StateFlow<EpgUi> = _epg.asStateFlow()

    /** Jetzt/Danach je tvg-id (klein geschrieben) für die angezeigte Senderliste. */
    private val _nowNext = MutableStateFlow<Map<String, NowNext>>(emptyMap())
    val nowNext: StateFlow<Map<String, NowNext>> = _nowNext.asStateFlow()
    private var epgJob: Job? = null

    private fun refreshEpgIfStale(url: String) {
        viewModelScope.launch { refreshEpgIfStaleAndWait(url) }
    }

    private suspend fun refreshEpgIfStaleAndWait(url: String) {
        val s = withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.epgSummary() }.getOrNull() }
        _epg.update { it.copy(summary = s) }
        if (s == null || ageHours(s.importedAtUnix) >= EPG_MAX_AGE_HOURS) {
            loadEpg(url)
            epgJob?.join()
        }
    }

    /** Programmführer im Hintergrund neu laden (die Liste bleibt bedienbar). */
    fun loadEpg(url: String? = null) {
        if (epgJob?.isActive == true) return
        epgJob = viewModelScope.launch {
            _epg.update { it.copy(loading = true, error = null) }
            try {
                val summary = withContext(Dispatchers.IO) {
                    val u = url ?: iptv.playlistUrl() ?: return@withContext null
                    iptv.playlistStore.importEpg(u, iptv.groupVisibility.hiddenGroups())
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

    /** Speichert die EPG-Quelle (`null` = nur Anbieter); `done(null)` bei Erfolg, sonst Fehlertext. */
    fun setEpgSource(url: String?, done: (String?) -> Unit) {
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) {
                try { iptv.playlistStore.setEpgSourceUrl(url); null } catch (e: CoreException) { e.message ?: "Ungültige URL" }
            }
            done(err)
        }
    }

    private suspend fun updateNowNext(channels: List<Channel>) {
        val ids = channels.mapNotNull { it.tvgId }.distinct()
        if (ids.isEmpty()) { _nowNext.value = emptyMap(); return }
        val now = System.currentTimeMillis() / 1000
        val list = withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.nowNext(ids, now) }.getOrDefault(emptyList()) }
        _nowNext.value = list.associateBy { it.tvgId.lowercase() }
    }

    /** Jetzt/Danach regelmäßig aktualisieren (vom Bildschirm einmal pro Minute aufgerufen). */
    fun tickNowNext() {
        viewModelScope.launch { updateNowNext(_channels.value) }
    }

    fun programmes(tvgId: String, from: Long, to: Long): List<Programme> =
        runCatching { iptv.playlistStore.programmes(tvgId, from, to) }.getOrDefault(emptyList())

    fun consumeResume() {
        _resume.value = null
    }

    /** Nach dem Schließen des Players: Favoriten und „Zuletzt gesehen“ können sich geändert haben. */
    fun refreshFavorites() {
        viewModelScope.launch {
            val (n, r) = withContext(Dispatchers.IO) {
                runCatching { iptv.playlistStore.favorites().size }.getOrDefault(0) to
                    runCatching { iptv.playlistStore.recentChannels().size }.getOrDefault(0)
            }
            _state.update { s -> if (s is UiState.Ready) s.copy(favoritesCount = n, recentCount = r) else s }
            if (selectedGroupKey.value == RECENT_KEY) selectGroup(null, recent = true)
        }
    }

    /** Leert „Zuletzt gesehen“ (die Gruppe verschwindet dann aus der Übersicht). */
    fun clearRecent() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { iptv.playlistStore.clearRecent() } }
            refreshFavorites()
        }
    }

    // --- Favoriten-Verwaltung ---

    /** Favorit umschalten (langes OK / langes Tippen in der Senderliste). Gibt den neuen Zustand zurück. */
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

    /** Speichert Reihenfolge und entfernt die abgewählten Favoriten. */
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

    /** Lädt die Sender einer Gruppe (oder die Favoriten) aus der Datenbank. */
    fun selectGroup(group: String?, favorites: Boolean = false, recent: Boolean = false) {
        channelJob?.cancel()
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

    /** Mehrere Gruppen auf einmal ein-/ausblenden (Alle, Filtertreffer). */
    fun setGroupsHidden(groups: List<String?>, hidden: Boolean) {
        if (groups.isEmpty()) return
        val keys = groups.map(::groupKey).toSet()
        _state.update { s -> if (s is UiState.Ready) s.copy(hidden = if (hidden) s.hidden + keys else s.hidden - keys) else s }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                iptv.groupVisibility.setHiddenMany(groups, hidden)
            } catch (e: StoreException) {
                // Speichern fehlgeschlagen: UI-Zustand zurücksetzen.
                _state.update { s -> if (s is UiState.Ready) s.copy(hidden = iptv.groupVisibility.hiddenGroups().toSet()) else s }
            }
        }
    }
}
