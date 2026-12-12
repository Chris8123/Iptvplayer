package de.iptvplayer.app.player

import android.app.Application
import androidx.annotation.OptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import de.iptvplayer.app.IptvApp
import de.iptvplayer.core.Channel
import de.iptvplayer.core.ChannelPrefs
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.LastPlayed
import de.iptvplayer.core.NowNext
import de.iptvplayer.core.Programme
import de.iptvplayer.core.PlayerSettings
import de.iptvplayer.core.Episode
import de.iptvplayer.core.VodItem
import de.iptvplayer.core.VodKind
import de.iptvplayer.core.probeStream
import de.iptvplayer.core.clampAudioDelay
import de.iptvplayer.core.effectiveAudioDelay
import de.iptvplayer.core.GlobalAudioDelay
import de.iptvplayer.core.displayName
import de.iptvplayer.core.locateChannelNumber
import de.iptvplayer.core.prepareStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

/** Eine Gruppe in der Reihenfolge der Senderliste. `firstNumber` = null bei Favoriten. */
data class LineupGroup(val name: String?, val count: Int, val favorites: Boolean, val firstNumber: Int?, val recent: Boolean = false) {
    /** Favoriten und „Zuletzt gesehen“: ohne Kanalnummern. */
    val special: Boolean get() = favorites || recent
}

private const val RECENT_TITLE = "🕘 Zuletzt gesehen"

/** Anzeigename der Gruppe (Favoriten, Zuletzt gesehen oder Gruppenname). */
val LineupGroup.title: String
    get() = if (favorites) "★ Favoriten" else if (recent) RECENT_TITLE else name ?: "Ohne Gruppe"

/** BANNER = Info-Leiste mit Fokus in der Kachelreihe (EPG, Verlauf, letzte Sender). */
enum class Overlay { NONE, INFO, INFO_FULL, BANNER, LIST, MENU, AUDIO, SUBTITLES, GUIDE }

/** Film oder Folge im Player. `episodes` = Folgen der Staffel (für „Nächste Folge“). */
data class VodPlayback(
    val item: VodItem,
    val episode: Episode?,
    val url: String,
    val episodes: List<Episode> = emptyList(),
    /** Catch-up (Archiv des Panels): keine Position merken, Einstellungen des Senders nutzen. */
    val catchup: Boolean = false,
    /** Schlüssel für Ton/Untertitel/Lip-Sync (bei Catch-up die Sender-URL). */
    val prefsKey: String = url,
) {
    val nextEpisode: Episode? get() = episode?.let { e -> episodes.getOrNull(episodes.indexOfFirst { it.id == e.id } + 1) }
}

data class PlayerUi(
    val active: Boolean = false,
    val lineup: List<LineupGroup> = emptyList(),
    val groupIndex: Int = 0,
    val channels: List<Channel> = emptyList(),
    val index: Int = 0,
    /** Gruppe, die gerade im Senderlisten-Overlay angezeigt wird. */
    val listGroupIndex: Int = 0,
    val listChannels: List<Channel> = emptyList(),
    val prefs: ChannelPrefs = ChannelPrefs(false, 0, null, null),
    val settings: PlayerSettings = PlayerSettings(false, 1u, 0u, false, false),
    /** Lip-Sync für alle Sender (statt pro Sender). */
    val globalDelay: GlobalAudioDelay = GlobalAudioDelay(false, 0),
    val engine: EngineState = EngineState(),
    val overlay: Overlay = Overlay.INFO,
    val showStats: Boolean = false,
    val digits: String = "",
    val sleepEndsAtMs: Long? = null,
    val message: String? = null,
    /** Gesetzt, wenn ein Film/eine Folge läuft (statt Live-TV). */
    val vod: VodPlayback? = null,
    /** Vom Nutzer pausiert (für den Home-Assistant-Status). */
    val paused: Boolean = false,
) {
    val channel: Channel? get() = channels.getOrNull(index)
    val group: LineupGroup? get() = lineup.getOrNull(groupIndex)
    fun numberOf(groupIdx: Int, idx: Int): Int? = lineup.getOrNull(groupIdx)?.firstNumber?.let { it + idx }
}

/** Sleep-Timer-Stufen in Minuten (0 = aus). */
private val SLEEP_STEPS = intArrayOf(0, 15, 30, 60, 90, 120)
private const val AUDIO_DELAY_STEP_MS = 20
private const val DIGIT_TIMEOUT_MS = 2_000L
private const val MAX_CHANNELS = 20_000u

@OptIn(UnstableApi::class)
class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private val iptv = app as IptvApp
    private val store get() = iptv.playlistStore

    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui.asStateFlow()

    private val _engine = MutableStateFlow<PlayerEngine?>(null)
    /** Aktueller Player (wird bei Decoder-/Puffer-Wechsel neu gebaut). */
    val engine: StateFlow<PlayerEngine?> = _engine.asStateFlow()

    /** Jetzt/Danach je tvg-id (klein) für laufende Gruppe und Senderliste. */
    /** Zuletzt gesehene Sender (neueste zuerst, max. 10) für die Kacheln der Info-Leiste. */
    private val _recent = MutableStateFlow<List<Channel>>(emptyList())
    val recent: StateFlow<List<Channel>> = _recent.asStateFlow()

    private val _nowNext = MutableStateFlow<Map<String, NowNext>>(emptyMap())
    val nowNext: StateFlow<Map<String, NowNext>> = _nowNext.asStateFlow()

    fun programmes(tvgId: String, from: Long, to: Long): List<Programme> =
        runCatching { store.programmes(tvgId, from, to) }.getOrDefault(emptyList())

    /** Archivtage (Catch-up) je Sender, 0 = kein Archiv. */
    fun archiveDays(urls: List<String>): List<Int> =
        runCatching { store.archiveDays(urls).map { it.toInt() } }.getOrDefault(emptyList())

    /** Vergangene Sendung aus dem Archiv des Panels abspielen (spulbar wie ein Film). */
    fun startCatchup(ch: Channel, p: Programme) {
        viewModelScope.launch {
            val tz = java.util.TimeZone.getDefault().getOffset(p.start * 1000) / 1000
            val candidates = withContext(Dispatchers.IO) {
                runCatching { store.catchupUrls(ch.url, p.start, p.stop, tz) }.getOrDefault(emptyList())
            }
            if (candidates.isEmpty()) {
                _ui.update { it.copy(message = "Diese Sendung ist nicht (mehr) im Archiv") }
                return@launch
            }
            val item = VodItem(VodKind.MOVIE, "0", "${displayName(ch.name).name} · ${p.title}", ch.logo, null, null, null, p.description, candidates.first())
            startVod(VodPlayback(item, null, candidates.first(), catchup = true, prefsKey = ch.url), 0, candidates)
        }
    }

    /** Lädt Jetzt/Danach für die Sender der aktuellen und der angezeigten Gruppe. */
    fun refreshNowNext() {
        val s = _ui.value
        val ids = (s.channels + s.listChannels + _recent.value).mapNotNull { it.tvgId }.distinct()
        if (ids.isEmpty()) return
        viewModelScope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { store.nowNext(ids, System.currentTimeMillis() / 1000) }.getOrDefault(emptyList())
            }
            _nowNext.value = list.associateBy { it.tvgId.lowercase() }
        }
    }

    private val _tracks = MutableStateFlow(Tracks.EMPTY)
    val tracks: StateFlow<Tracks> = _tracks.asStateFlow()

    private var playlistUrl: String? = null
    /** Vorheriger Sender für „Letzter Kanal“: (Gruppe, Index). */
    private var previous: Pair<Int, Int>? = null
    private var digitJob: Job? = null
    private var sleepJob: Job? = null
    private var playJob: Job? = null
    private var prefsJob: Job? = null
    private var stoppedInBackground = false

    private val trackListener = object : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) {
            _tracks.value = tracks
        }
    }

    /** Startet den Player mit einer Senderliste ab `groupIndex`/`index`. */
    fun start(lineup: List<LineupGroup>, groupIndex: Int, index: Int) {
        if (lineup.isEmpty()) return
        viewModelScope.launch {
            val (url, settings, global) = withContext(Dispatchers.IO) {
                Triple(iptv.playlistUrl(), store.playerSettings(), runCatching { store.globalAudioDelay() }.getOrDefault(GlobalAudioDelay(false, 0)))
            }
            playlistUrl = url
            previous = null
            _ui.value = PlayerUi(active = true, lineup = lineup, settings = settings, globalDelay = global)
            ensureEngine(settings)
            playAt(groupIndex, index)
        }
    }

    /** Von außen (Home Assistant): Sender `index` der Gruppe `groupIndex` abspielen. */
    fun playExternal(lineup: List<LineupGroup>, groupIndex: Int, index: Int) {
        val s = _ui.value
        if (s.active && s.vod == null && s.lineup == lineup) {
            playAt(groupIndex, index)
        } else {
            if (s.active) close()
            start(lineup, groupIndex, index)
        }
    }

    /** Spielt den zuletzt gesehenen Sender, falls er noch in der Liste ist. */
    fun resume(lineup: List<LineupGroup>, last: LastPlayed) {
        viewModelScope.launch {
            val gi = lineup.indexOfFirst { if (last.fromFavorites) it.favorites else !it.special && it.name == last.group }
            if (gi < 0) return@launch
            val list = withContext(Dispatchers.IO) { loadGroup(lineup[gi]) }
            val idx = list.indexOfFirst { it.url == last.url }
            if (idx >= 0) start(lineup, gi, idx)
        }
    }

    // --- Filme und Serien ---

    private var progressJob: Job? = null
    /** Position beim Wechsel in den Hintergrund (Film). */
    private var vodResumeMs: Long = 0

    /** Startet einen Film oder eine Folge ab `startMs`. */
    /** `candidates`: Catch-up-Adressen; die erste, die wirklich Video liefert, wird gespielt. */
    fun startVod(p: VodPlayback, startMs: Long, candidates: List<String> = emptyList()) {
        viewModelScope.launch {
            val (url, settings, global) = withContext(Dispatchers.IO) {
                Triple(iptv.playlistUrl(), store.playerSettings(), runCatching { store.globalAudioDelay() }.getOrDefault(GlobalAudioDelay(false, 0)))
            }
            playlistUrl = url
            previous = null
            _ui.value = PlayerUi(active = true, settings = settings, globalDelay = global, vod = p)
            ensureEngine(settings)
            if (candidates.isEmpty()) return@launch playVod(p, startMs)
            // Laufenden Stream vorher beenden: Viele Panels erlauben nur eine Verbindung.
            _engine.value?.stop()
            _ui.update { it.copy(engine = EngineState(EngineStatus.CONNECTING), message = "Archiv wird gesucht …") }
            var firstError: String? = null
            val found = withContext(Dispatchers.IO) {
                candidates.firstOrNull { c ->
                    try { probeStream(c, url.orEmpty()); true } catch (e: CoreException) { if (firstError == null) firstError = e.message; false }
                }
            }
            // Inzwischen geschlossen oder etwas anderes gestartet: nicht im Hintergrund abspielen.
            if (!_ui.value.active || _ui.value.vod != p) return@launch
            if (found == null) {
                _ui.update { it.copy(engine = EngineState(EngineStatus.FAILED, error = "${firstError ?: "Archiv nicht erreichbar"} · ${candidates.size} Varianten geprüft"), message = null) }
            } else {
                playVod(p.copy(url = found), startMs)
            }
        }
    }

    private fun playVod(p: VodPlayback, startMs: Long) {
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val engine = _engine.value ?: return@launch
            val prefs = withContext(Dispatchers.IO) {
                runCatching { store.channelPrefs(p.prefsKey) }.getOrDefault(ChannelPrefs(false, 0, null, null))
            }
            _ui.update { it.copy(vod = p, prefs = prefs, overlay = Overlay.INFO, message = null, paused = false) }
            val src = try {
                prepareStream(p.url, playlistUrl.orEmpty(), null, null)
            } catch (e: CoreException) {
                engine.stop()
                _ui.update { it.copy(engine = EngineState(EngineStatus.FAILED, error = e.message)) }
                return@launch
            }
            engine.audioDelayUs = effectiveAudioDelay(prefs.audioDelayMs, _ui.value.globalDelay) * 1000L
            applyTrackPrefs(engine, prefs)
            engine.onEnded = { onVodEnded() }
            engine.play(src, vod = true, startMs = startMs)
            progressJob?.cancel()
            progressJob = viewModelScope.launch { while (true) { delay(15_000); saveVodProgress() } }
        }
    }

    /** Merkt die Position (alle 15 s, beim Schließen und am Ende). */
    private fun saveVodProgress(ended: Boolean = false) {
        val v = _ui.value.vod ?: return
        if (v.catchup) return
        val p = _engine.value?.player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: 0L
        val pos = if (ended && dur > 0) dur else p.currentPosition
        if (pos <= 0) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { store.vodSaveProgress(v.item, v.episode, pos.toULong(), dur.toULong()) }
        }
    }

    private fun onVodEnded() {
        saveVodProgress(ended = true)
        val v = _ui.value.vod ?: return
        val next = v.nextEpisode
        if (next == null) {
            close()
            return
        }
        playVod(v.copy(episode = next, url = next.url), 0)
        _ui.update { it.copy(message = "Nächste Folge: ${next.title}") }
    }

    fun nextEpisode() {
        val v = _ui.value.vod ?: return
        val next = v.nextEpisode ?: return
        saveVodProgress()
        playVod(v.copy(episode = next, url = next.url), 0)
    }

    /** Spulen um `deltaMs` (negativ = zurück). */
    fun seekBy(deltaMs: Long) {
        val p = _engine.value?.player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + deltaMs).coerceIn(0, (dur - 1_000).coerceAtLeast(0)))
        _ui.update { if (it.overlay == Overlay.NONE) it.copy(overlay = Overlay.INFO) else it }
    }

    fun seekTo(ms: Long) {
        _engine.value?.player?.seekTo(ms.coerceAtLeast(0))
    }

    fun togglePause() {
        val p = _engine.value?.player ?: return
        p.playWhenReady = !p.playWhenReady
        if (!p.playWhenReady) saveVodProgress()
        _ui.update { it.copy(overlay = Overlay.INFO, paused = !p.playWhenReady) }
    }

    /** Gruppe und Sender beim letzten Schließen (für die Übersicht). */
    var lastClosed: Pair<LineupGroup, String>? = null
        private set

    fun close() {
        if (_ui.value.vod != null) saveVodProgress()
        progressJob?.cancel()
        _engine.value?.onEnded = null
        val cur = _ui.value
        val g = cur.group
        val ch = cur.channel
        if (g != null && ch != null) lastClosed = g to ch.url
        playJob?.cancel()
        digitJob?.cancel()
        sleepJob?.cancel()
        _engine.value?.let { it.player.removeListener(trackListener); it.release() }
        _engine.value = null
        playlistUrl = null
        _ui.value = PlayerUi()
    }

    private fun ensureEngine(settings: PlayerSettings) {
        val old = _engine.value
        if (old != null && old.settings == settings) return
        old?.let { it.player.removeListener(trackListener); it.release() }
        val e = PlayerEngine(getApplication(), settings) { st -> _ui.update { it.copy(engine = st) } }
        e.player.addListener(trackListener)
        _engine.value = e
    }

    private fun loadGroup(g: LineupGroup): List<Channel> = try {
        when {
            g.favorites -> store.favorites()
            g.recent -> store.recentChannels()
            else -> store.channels(g.name, 0u, MAX_CHANNELS)
        }
    } catch (e: CoreException) {
        emptyList()
    }

    /** Spielt Sender `index` aus Gruppe `groupIndex` (lädt die Gruppe bei Bedarf). */
    private fun playAt(groupIndex: Int, index: Int, preloaded: List<Channel>? = null) {
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val cur = _ui.value
            val g = cur.lineup.getOrNull(groupIndex) ?: return@launch
            val channels = preloaded
                ?: if (groupIndex == cur.groupIndex && cur.channels.isNotEmpty()) cur.channels
                else withContext(Dispatchers.IO) { loadGroup(g) }
            if (channels.isEmpty()) {
                _ui.update { it.copy(message = "Gruppe ist leer") }
                return@launch
            }
            val idx = index.coerceIn(0, channels.lastIndex)
            if (cur.channel != null && (groupIndex != cur.groupIndex || idx != cur.index)) previous = cur.groupIndex to cur.index
            val ch = channels[idx]
            val prefs = withContext(Dispatchers.IO) {
                runCatching { store.channelPrefs(ch.url) }.getOrDefault(ChannelPrefs(false, 0, null, null))
            }
            _ui.update {
                it.copy(
                    groupIndex = groupIndex, channels = channels, index = idx, prefs = prefs,
                    listGroupIndex = groupIndex, listChannels = channels,
                    overlay = if (it.overlay == Overlay.LIST) Overlay.LIST else Overlay.INFO, message = null, paused = false,
                )
            }
            if (channels !== cur.channels) refreshNowNext()
            playChannel(ch, prefs, g.favorites)
        }
    }

    private suspend fun playChannel(ch: Channel, prefs: ChannelPrefs, fromFavorites: Boolean) {
        val engine = _engine.value ?: return
        val src = try {
            prepareStream(ch.url, playlistUrl.orEmpty(), ch.userAgent, ch.referrer)
        } catch (e: CoreException) {
            engine.stop()
            _ui.update { it.copy(engine = EngineState(EngineStatus.FAILED, error = e.message)) }
            return
        }
        engine.audioDelayUs = effectiveAudioDelay(prefs.audioDelayMs, _ui.value.globalDelay) * 1000L
        applyTrackPrefs(engine, prefs)
        engine.play(src)
        withContext(Dispatchers.IO) {
            runCatching { store.setLastPlayed(LastPlayed(ch.url, ch.group, fromFavorites)) }
            runCatching { store.addRecent(ch.url) }
            _recent.value = runCatching { store.recentChannels() }.getOrDefault(_recent.value)
        }
    }

    // --- Info-Leiste: Verlauf und letzte Sender ---

    /** Sender aus dem Verlauf abspielen – in seiner eigenen Gruppe (Zappen bleibt dort). */
    fun playRecent(ch: Channel) {
        viewModelScope.launch {
            val s = _ui.value
            val gi = s.lineup.indexOfFirst { !it.special && it.name == ch.group }
            val list = if (gi < 0) emptyList() else if (gi == s.groupIndex) s.channels else withContext(Dispatchers.IO) { loadGroup(s.lineup[gi]) }
            val idx = list.indexOfFirst { it.url == ch.url }
            when {
                idx >= 0 -> playAt(gi, idx, list)
                else -> {
                    // Gruppe ausgeblendet o. Ä.: über „Zuletzt gesehen“ abspielen.
                    val ri = ensureRecentGroup()
                    val recent = _recent.value
                    val r = recent.indexOfFirst { it.url == ch.url }
                    if (ri >= 0 && r >= 0) playAt(ri, r, recent) else _ui.update { it.copy(message = "Sender nicht mehr in der Liste") }
                }
            }
        }
    }

    /** Senderliste mit „Zuletzt gesehen“ öffnen. */
    fun showRecentList() {
        val ri = ensureRecentGroup()
        if (ri < 0) {
            _ui.update { it.copy(message = "Noch kein Verlauf") }
            return
        }
        _ui.update { it.copy(overlay = Overlay.LIST, listGroupIndex = ri, listChannels = _recent.value) }
        refreshNowNext()
    }

    /**
     * Index der Gruppe „Zuletzt gesehen“; fehlt sie (Player mit leerem Verlauf gestartet),
     * wird sie wie in der Übersicht nach den Favoriten eingefügt. -1 = Verlauf leer.
     */
    private fun ensureRecentGroup(): Int {
        val s = _ui.value
        s.lineup.indexOfFirst { it.recent }.takeIf { it >= 0 }?.let { return it }
        if (_recent.value.isEmpty()) return -1
        val at = if (s.lineup.firstOrNull()?.favorites == true) 1 else 0
        val shift = { i: Int -> if (i >= at) i + 1 else i }
        previous = previous?.let { (g, i) -> shift(g) to i }
        _ui.update {
            it.copy(
                lineup = it.lineup.toMutableList().apply { add(at, LineupGroup(null, _recent.value.size, favorites = false, firstNumber = null, recent = true)) },
                groupIndex = shift(it.groupIndex), listGroupIndex = shift(it.listGroupIndex),
            )
        }
        return at
    }

    private fun applyTrackPrefs(engine: PlayerEngine, prefs: ChannelPrefs) {
        val p = engine.player
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverrides()
            .setPreferredAudioLanguage(prefs.audioLang ?: Locale.getDefault().language)
            .setPreferredTextLanguage(prefs.subtitleLang)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, prefs.subtitleLang == null)
            .build()
    }

    // --- Umschalten ---

    /** `delta` +1 = Kanal hoch. Berücksichtigt „Kanalwechsel umkehren“. */
    fun zap(delta: Int) {
        val s = _ui.value
        if (s.channels.isEmpty()) return
        val d = if (s.settings.reverseZapping) -delta else delta
        playAt(s.groupIndex, Math.floorMod(s.index + d, s.channels.size))
    }

    fun lastChannel() {
        val (g, i) = previous ?: run {
            _ui.update { it.copy(message = "Noch kein letzter Sender") }
            return
        }
        playAt(g, i)
    }

    fun playFromList(index: Int) {
        val s = _ui.value
        // Die Liste der angezeigten Gruppe ist schon geladen: direkt übernehmen.
        playAt(s.listGroupIndex, index, s.listChannels)
        showOverlay(Overlay.INFO)
    }

    /** Aus dem TV-Guide: Sender der laufenden Gruppe abspielen. */
    fun playFromGuide(index: Int) {
        val s = _ui.value
        playAt(s.groupIndex, index)
        showOverlay(Overlay.INFO)
    }

    /** Im Senderlisten-Overlay die Gruppe wechseln (links/rechts). */
    fun browseGroup(delta: Int) {
        val s = _ui.value
        if (s.lineup.size < 2) return
        val gi = Math.floorMod(s.listGroupIndex + delta, s.lineup.size)
        viewModelScope.launch {
            val list = if (gi == s.groupIndex) s.channels else withContext(Dispatchers.IO) { loadGroup(s.lineup[gi]) }
            _ui.update { it.copy(listGroupIndex = gi, listChannels = list) }
            refreshNowNext()
        }
    }

    fun digit(d: Int) {
        val digits = (_ui.value.digits + d).takeLast(5)
        _ui.update { it.copy(digits = digits) }
        digitJob?.cancel()
        digitJob = viewModelScope.launch {
            delay(DIGIT_TIMEOUT_MS)
            commitDigits()
        }
    }

    fun commitDigits() {
        digitJob?.cancel()
        val s = _ui.value
        val n = s.digits.toUIntOrNull()
        _ui.update { it.copy(digits = "") }
        if (n == null) return
        val numbered = s.lineup.withIndex().filter { !it.value.special }
        val pos = locateChannelNumber(numbered.map { it.value.count.toUInt() }, n)
        if (pos == null) {
            _ui.update { it.copy(message = "Kanal $n gibt es nicht") }
            return
        }
        playAt(numbered[pos.groupIndex.toInt()].index, pos.index.toInt())
    }

    // --- Overlays ---

    fun showOverlay(o: Overlay) {
        _ui.update {
            if (o == Overlay.LIST) it.copy(overlay = o, listGroupIndex = it.groupIndex, listChannels = it.channels)
            else it.copy(overlay = o)
        }
    }

    fun hideOverlay() = _ui.update { it.copy(overlay = Overlay.NONE, message = null) }

    fun clearMessage() = _ui.update { it.copy(message = null) }

    fun toggleStats() = _ui.update { it.copy(showStats = !it.showStats) }

    // --- Einstellungen pro Sender ---

    fun changeAudioDelay(steps: Int) {
        val g = _ui.value.globalDelay
        if (g.enabled) updateGlobalDelay(g.copy(ms = clampAudioDelay(g.ms + steps * AUDIO_DELAY_STEP_MS)))
        else updatePrefs { it.copy(audioDelayMs = clampAudioDelay(it.audioDelayMs + steps * AUDIO_DELAY_STEP_MS)) }
    }

    fun resetAudioDelay() {
        val g = _ui.value.globalDelay
        if (g.enabled) updateGlobalDelay(g.copy(ms = 0)) else updatePrefs { it.copy(audioDelayMs = 0) }
    }

    /** Lip-Sync für alle Sender an/aus. Beim Einschalten wird der Wert des laufenden Senders übernommen. */
    fun toggleGlobalDelay() {
        val s = _ui.value
        updateGlobalDelay(if (s.globalDelay.enabled) s.globalDelay.copy(enabled = false) else GlobalAudioDelay(true, s.prefs.audioDelayMs))
    }

    private var globalJob: Job? = null

    private fun updateGlobalDelay(next: GlobalAudioDelay) {
        _ui.update { it.copy(globalDelay = next) }
        _engine.value?.audioDelayUs = effectiveAudioDelay(_ui.value.prefs.audioDelayMs, next) * 1000L
        globalJob?.cancel()
        globalJob = viewModelScope.launch {
            delay(300)
            withContext(Dispatchers.IO) { runCatching { store.setGlobalAudioDelay(next) } }
        }
    }

    fun toggleFavorite() = updatePrefs { it.copy(favorite = !it.favorite) }

    /** Favorit eines beliebigen Senders umschalten (langes OK in der Senderliste). */
    fun toggleFavoriteOf(ch: Channel) {
        viewModelScope.launch {
            val now = withContext(Dispatchers.IO) {
                runCatching {
                    val p = store.channelPrefs(ch.url)
                    store.setChannelPrefs(ch.url, p.copy(favorite = !p.favorite))
                    !p.favorite
                }.getOrNull()
            } ?: return@launch
            val name = displayName(ch.name).name
            _ui.update {
                it.copy(
                    prefs = if (it.channel?.url == ch.url) it.prefs.copy(favorite = now) else it.prefs,
                    message = if (now) "★ $name zu Favoriten hinzugefügt" else "$name aus Favoriten entfernt",
                )
            }
        }
    }

    private fun updatePrefs(change: (ChannelPrefs) -> ChannelPrefs) {
        val s = _ui.value
        // Lip-Sync/Spuren gelten pro Sender bzw. pro Film/Folge (gespeicherte URL).
        val key = s.vod?.prefsKey ?: s.channel?.url ?: return
        val next = change(s.prefs)
        _ui.update { it.copy(prefs = next) }
        _engine.value?.audioDelayUs = effectiveAudioDelay(next.audioDelayMs, s.globalDelay) * 1000L
        prefsJob?.cancel()
        prefsJob = viewModelScope.launch {
            delay(300) // Mehrfaches Drücken nur einmal speichern.
            withContext(Dispatchers.IO) { runCatching { store.setChannelPrefs(key, next) } }
        }
    }

    /** Audio- oder Untertitelspur wählen. `trackGroup` = null → Untertitel aus. */
    fun selectTrack(type: Int, group: Tracks.Group?, trackIndex: Int) {
        val engine = _engine.value ?: return
        val p = engine.player
        val b = p.trackSelectionParameters.buildUpon()
        if (group == null) {
            b.setTrackTypeDisabled(type, true).clearOverridesOfType(type)
        } else {
            b.setTrackTypeDisabled(type, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
        }
        p.trackSelectionParameters = b.build()
        val lang = group?.getTrackFormat(trackIndex)?.let { it.language ?: it.label }
        updatePrefs {
            if (type == C.TRACK_TYPE_AUDIO) it.copy(audioLang = lang) else it.copy(subtitleLang = lang)
        }
        showOverlay(Overlay.NONE)
    }

    // --- Globale Player-Einstellungen ---

    private fun updateSettings(rebuild: Boolean, change: (PlayerSettings) -> PlayerSettings) {
        val next = change(_ui.value.settings)
        _ui.update { it.copy(settings = next) }
        viewModelScope.launch(Dispatchers.IO) { runCatching { store.setPlayerSettings(next) } }
        if (rebuild) {
            val pos = _engine.value?.player?.currentPosition ?: 0L
            ensureEngine(next)
            val s = _ui.value
            if (s.vod != null) playVod(s.vod, pos) else playAt(s.groupIndex, s.index)
        }
    }

    fun cycleAspect() = updateSettings(false) { it.copy(aspectMode = ((it.aspectMode.toInt() + 1) % 3).toUByte()) }
    fun toggleDecoder() = updateSettings(true) { it.copy(preferSoftwareDecoder = !it.preferSoftwareDecoder) }
    fun cycleBuffer() = updateSettings(true) { it.copy(bufferProfile = ((it.bufferProfile.toInt() + 1) % 3).toUByte()) }
    fun toggleReverse() = updateSettings(false) { it.copy(reverseZapping = !it.reverseZapping) }
    fun toggleResume() = updateSettings(false) { it.copy(resumeLastChannel = !it.resumeLastChannel) }

    fun cycleSleep() {
        val s = _ui.value
        val remainingMin = s.sleepEndsAtMs?.let { ((it - System.currentTimeMillis()) / 60_000).toInt() } ?: 0
        val next = SLEEP_STEPS.firstOrNull { it > remainingMin } ?: 0
        sleepJob?.cancel()
        if (next == 0) {
            _ui.update { it.copy(sleepEndsAtMs = null) }
            return
        }
        val endsAt = System.currentTimeMillis() + next * 60_000L
        _ui.update { it.copy(sleepEndsAtMs = endsAt) }
        sleepJob = viewModelScope.launch {
            delay(next * 60_000L)
            close()
        }
    }

    /** Erneut versuchen: Sender komplett neu vorbereiten (auch nach Fehler in der URL-Prüfung). */
    fun retry() {
        val s = _ui.value
        if (s.vod != null) playVod(s.vod, _engine.value?.player?.currentPosition ?: 0L) else playAt(s.groupIndex, s.index)
    }

    // --- Lebenszyklus: im Hintergrund nicht weiter streamen ---

    fun onAppStop() {
        val e = _engine.value ?: return
        stoppedInBackground = true
        if (_ui.value.vod != null) {
            vodResumeMs = e.player.currentPosition
            saveVodProgress()
        }
        e.stop()
    }

    fun onAppStart() {
        if (!stoppedInBackground) return
        stoppedInBackground = false
        val s = _ui.value
        if (s.active && s.vod != null) playVod(s.vod, vodResumeMs)
        else if (s.active) playAt(s.groupIndex, s.index)
    }

    override fun onCleared() {
        close()
    }
}
