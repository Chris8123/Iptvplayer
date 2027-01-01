package de.iptvplayer.app.player

import de.iptvplayer.app.ui.full
import de.iptvplayer.core.StandbyWatch
import de.iptvplayer.core.TimeshiftStatus
import android.os.SystemClock
import de.iptvplayer.app.R
import de.iptvplayer.app.str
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
import de.iptvplayer.core.Reminder
import de.iptvplayer.core.Timeshift
import de.iptvplayer.core.PlayerSettings
import de.iptvplayer.core.Episode
import de.iptvplayer.core.VodItem
import de.iptvplayer.core.VodKind
import de.iptvplayer.core.probeStream
import de.iptvplayer.core.clampAudioDelay
import de.iptvplayer.core.effectiveAudioDelay
import de.iptvplayer.core.pinIsSet
import de.iptvplayer.core.pinUnlocked
import de.iptvplayer.core.GlobalAudioDelay
import de.iptvplayer.app.ui.cachedDisplayName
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

data class LineupGroup(val name: String?, val count: Int, val favorites: Boolean, val firstNumber: Int?, val recent: Boolean = false) {
    val special: Boolean get() = favorites || recent
}

val LineupGroup.title: String
    get() = if (favorites) str(R.string.favourites) else if (recent) str(R.string.recently_watched) else name?.let { if (it.endsWith(" ")) cachedDisplayName(it).full else it } ?: str(R.string.no_group)

enum class Overlay { NONE, INFO, INFO_FULL, BANNER, LIST, MENU, AUDIO, SUBTITLES, GUIDE }

data class VodPlayback(
    val item: VodItem,
    val episode: Episode?,
    val url: String,
    val episodes: List<Episode> = emptyList(),

    val catchup: Boolean = false,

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

    val listGroupIndex: Int = 0,
    val listChannels: List<Channel> = emptyList(),
    val prefs: ChannelPrefs = ChannelPrefs(false, 0, null, null),
    val channelProtected: Boolean = false,
    val canProtect: Boolean = false,
    val archived: Boolean = false,
    val settings: PlayerSettings = PlayerSettings(false, 1u, 0u, false, false, true),

    val globalDelay: GlobalAudioDelay = GlobalAudioDelay(false, 0),
    val engine: EngineState = EngineState(),
    val overlay: Overlay = Overlay.INFO,
    val showStats: Boolean = false,
    val digits: String = "",
    val sleepEndsAtMs: Long? = null,
    val message: String? = null,
    val success: String? = null,

    val vod: VodPlayback? = null,

    val paused: Boolean = false,

    val nextUpSecs: Int? = null,

    val nextUpDismissed: Boolean = false,

    val timeshift: TimeshiftUi? = null,

    val standby: Channel? = null,
) {
    val channel: Channel? get() = channels.getOrNull(index)
    val group: LineupGroup? get() = lineup.getOrNull(groupIndex)
    fun numberOf(groupIdx: Int, idx: Int, ch: Channel?): Int? = ch?.number?.toInt() ?: lineup.getOrNull(groupIdx)?.firstNumber?.let { it + idx }
}

data class TimeshiftUi(

    val waiting: Boolean = true,
    val bufferedSecs: Int = 0,

    val behindSecs: Int = 0,
)

private const val TIMESHIFT_MAX_SECS = 90 * 60
private const val TIMESHIFT_MAX_BYTES = 2L * 1024 * 1024 * 1024

private const val TIMESHIFT_KEEP_FREE = 512L * 1024 * 1024

private const val NEXT_UP_SECS = 20

val SLEEP_STEPS = intArrayOf(0, 5, 10, 15, 30, 45, 60, 90, 120)
private const val AUDIO_DELAY_STEP_MS = 20
private const val DIGIT_TIMEOUT_MS = 2_000L
private const val MAX_CHANNELS = 20_000u
private const val RECENT_AFTER_MS = 10_000L
private const val FAST_ZAP_MS = 250L
private const val ZAP_NEIGHBOURS = 5
private const val LIST_MARGIN = 12
private const val STANDBY_RETRY_MS = 10 * 60_000L

@OptIn(UnstableApi::class)
class PlayerViewModel(app: Application) : AndroidViewModel(app) {
    private val iptv = app as IptvApp
    private val store get() = iptv.playlistStore
    private val connectivity = app.getSystemService(android.net.ConnectivityManager::class.java)

    init {
        viewModelScope.launch(Dispatchers.IO) { java.io.File(app.cacheDir, "timeshift").deleteRecursively() }
    }

    private val _ui = MutableStateFlow(PlayerUi())
    val ui: StateFlow<PlayerUi> = _ui.asStateFlow()

    private val _engine = MutableStateFlow<PlayerEngine?>(null)

    val engine: StateFlow<PlayerEngine?> = _engine.asStateFlow()

    private val _recent = MutableStateFlow<List<Channel>>(emptyList())
    val recent: StateFlow<List<Channel>> = _recent.asStateFlow()

    private val _nowNext = MutableStateFlow<Map<String, NowNext>>(emptyMap())
    val nowNext: StateFlow<Map<String, NowNext>> = _nowNext.asStateFlow()

    fun programmes(tvgId: String, from: Long, to: Long): List<Programme> =
        runCatching { store.programmes(tvgId, from, to) }.getOrDefault(emptyList())

    fun archiveDays(urls: List<String>): List<Int> =
        runCatching { store.archiveDays(urls).map { it.toInt() } }.getOrDefault(emptyList())

    fun startCatchup(ch: Channel, p: Programme) {
        viewModelScope.launch {
            val tz = java.util.TimeZone.getDefault().getOffset(p.start * 1000) / 1000
            val candidates = withContext(Dispatchers.IO) {
                runCatching { store.catchupUrls(ch.url, p.start, p.stop, tz) }.getOrDefault(emptyList())
            }
            if (candidates.isEmpty()) {
                _ui.update { it.copy(message = str(R.string.this_programme_is_not_or)) }
                return@launch
            }
            val item = VodItem(VodKind.MOVIE, "0", "${cachedDisplayName(ch.name).name} · ${p.title}", ch.logo, null, null, null, p.description, candidates.first())
            startVod(VodPlayback(item, null, candidates.first(), catchup = true, prefsKey = ch.url), 0, candidates)
        }
    }

    val pictureInPicture = MutableStateFlow(false)

    private var listRange = IntRange.EMPTY
    private var nowNextJob: Job? = null

    fun showListRange(first: Int, last: Int) {
        listRange = (first - LIST_MARGIN)..(last + LIST_MARGIN)
        refreshNowNext()
    }

    fun refreshNowNext() {
        val s = _ui.value
        val near = s.channels.slice(s.channels.indices.intersectRange(s.index - ZAP_NEIGHBOURS, s.index + ZAP_NEIGHBOURS))
        val listed = s.listChannels.slice(s.listChannels.indices.intersectRange(listRange.first, listRange.last))
        val ids = (near + listed + _recent.value).mapNotNull { it.tvgId }.distinct()
        if (ids.isEmpty()) return
        nowNextJob?.cancel()
        nowNextJob = viewModelScope.launch {
            val list = withContext(Dispatchers.IO) {
                runCatching { store.nowNext(ids, System.currentTimeMillis() / 1000) }.getOrDefault(emptyList())
            }
            _nowNext.value = list.associateBy { it.tvgId.lowercase() }
        }
    }

    private val _tracks = MutableStateFlow(Tracks.EMPTY)
    val tracks: StateFlow<Tracks> = _tracks.asStateFlow()

    private var previous: Pair<Int, Int>? = null
    private var digitJob: Job? = null
    private var sleepJob: Job? = null
    private var playJob: Job? = null
    private var prefsJob: Job? = null
    private var resumeJob: Job? = null
    private var stoppedInBackground = false
    private var pausedInBackground = false
    private var lastZapMs = 0L

    private val trackListener = object : Player.Listener {
        override fun onTracksChanged(tracks: Tracks) {
            _tracks.value = tracks
            val audio = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO && it.length > 0 }
            if (audio.isNotEmpty() && audio.none { it.isSupported(false) }) {
                val formats = audio.map { it.getTrackFormat(0).sampleMimeType?.substringAfter('/') ?: "?" }.distinct().joinToString()
                _ui.update { it.copy(message = str(R.string.no_sound_audio_format_unsupported, formats)) }
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            val external = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS || reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY
            if (!playWhenReady && external) _ui.update { it.copy(paused = true, overlay = Overlay.INFO) }
        }
    }

    fun start(lineup: List<LineupGroup>, groupIndex: Int, index: Int) {
        if (lineup.isEmpty()) return
        viewModelScope.launch {
            val (settings, global) = withContext(Dispatchers.IO) {
                _recent.value = runCatching { store.recentChannels() }.getOrDefault(emptyList())
                store.playerSettings() to runCatching { store.globalAudioDelay() }.getOrDefault(GlobalAudioDelay(false, 0))
            }
            previous = null
            _ui.value = PlayerUi(active = true, lineup = lineup, settings = settings, globalDelay = global)
            ensureEngine(settings)
            playAt(groupIndex, index)
        }
    }

    fun playExternal(lineup: List<LineupGroup>, groupIndex: Int, index: Int) {
        val s = _ui.value
        if (s.active && s.vod == null && s.lineup == lineup) {
            playAt(groupIndex, index)
        } else {
            if (s.active) close()
            start(lineup, groupIndex, index)
        }
    }

    private var timeshift: Timeshift? = null
    private var tsJob: Job? = null

    fun pauseLive() {
        val s = _ui.value
        val ch = s.standby ?: s.channel ?: return
        val engine = _engine.value ?: return
        if (s.vod != null) return
        val ts = s.timeshift
        if (ts != null) {
            if (ts.waiting) resumeTimeshift() else togglePause()
            return
        }
        if (s.paused) {
            playAt(s.groupIndex, s.index)
            return
        }
        engine.stop()
        _ui.update { it.copy(timeshift = TimeshiftUi(), paused = true, overlay = Overlay.INFO) }
        tsJob?.cancel()
        tsJob = viewModelScope.launch {
            val dir = engine.timeshiftDir
            val started = withContext(Dispatchers.IO) {
                val free = (dir.parentFile ?: dir).usableSpace - TIMESHIFT_KEEP_FREE
                val maxBytes = minOf(TIMESHIFT_MAX_BYTES, free).coerceAtLeast(0)
                if (maxBytes < 64L * 1024 * 1024) return@withContext Result.failure(IllegalStateException(str(R.string.not_enough_free_storage)))
                runCatching {
                    val (stream, playlist) = iptv.originOf(ch.url)
                    Timeshift.start(stream, playlist.orEmpty(), ch.userAgent, ch.referrer, dir.path, TIMESHIFT_MAX_SECS.toUInt(), maxBytes.toULong())
                }
            }
            val t = started.getOrElse { e ->
                _ui.update { it.copy(timeshift = null, paused = false) }
                playAt(_ui.value.groupIndex, _ui.value.index, message = str(R.string.timeshift_not_possible, e.message))
                return@launch
            }
            timeshift = t

            while (true) {
                val st = withContext(Dispatchers.IO) { t.statusOrNull() } ?: return@launch
                if (!st.recording) {
                    goLive(str(R.string.timeshift_ended, st.error ?: str(R.string.connection_gone)))
                    return@launch
                }
                val p = _engine.value?.player
                val behind = if (_ui.value.timeshift?.waiting == false && p != null && p.duration > 0) {
                    ((p.duration - p.currentPosition) / 1000).toInt().coerceAtLeast(0)
                } else st.bufferedSecs.toInt()
                _ui.update { u -> u.timeshift?.let { u.copy(timeshift = it.copy(bufferedSecs = st.bufferedSecs.toInt(), behindSecs = behind)) } ?: u }
                delay(1_000)
            }
        }
    }

    private fun resumeTimeshift() {
        val t = timeshift ?: return
        if (resumeJob?.isActive == true) return
        resumeJob = viewModelScope.launch {
            repeat(60) {
                val st = withContext(Dispatchers.IO) { t.statusOrNull() } ?: return@launch
                if (st.segments >= 1u) {
                    _engine.value?.playTimeshift(st.playlist)
                    _ui.update { u -> u.copy(paused = false, timeshift = u.timeshift?.copy(waiting = false)) }
                    return@launch
                }
                if (!st.recording) return@launch
                delay(250)
            }
            _ui.update { it.copy(message = str(R.string.buffer_still_empty_please_try)) }
        }
    }

    private fun Timeshift.statusOrNull(): TimeshiftStatus? = try { status() } catch (_: IllegalStateException) { null }

    fun goLive(message: String? = null) {
        stopTimeshift()
        val s = _ui.value
        if (s.channel != null && s.vod == null) playAt(s.groupIndex, s.index, message = message)
    }

    private fun stopTimeshift() {
        tsJob?.cancel()
        tsJob = null
        resumeJob?.cancel()
        resumeJob = null
        val t = timeshift
        timeshift = null
        if (t != null) viewModelScope.launch(Dispatchers.IO) { t.stop(); t.close() }
        if (_ui.value.timeshift != null) _ui.update { it.copy(timeshift = null, paused = false) }
    }

    private val _reminder = MutableStateFlow<Reminder?>(null)

    val reminder: StateFlow<Reminder?> = _reminder.asStateFlow()

    fun showReminder(r: Reminder) { _reminder.value = r }

    fun dismissReminder() { _reminder.value = null }

    suspend fun switchToReminder(lineup: List<LineupGroup>): Boolean {
        val r = _reminder.value ?: return false
        return switchTo(lineup, r.url).also { if (it) _reminder.value = null }
    }

    suspend fun playFavourite(lineup: List<LineupGroup>, name: String) {
        val ch = withContext(Dispatchers.IO) { runCatching { store.favorites() }.getOrDefault(emptyList()).firstOrNull { cachedDisplayName(it.name).name == name } }
        if (ch != null) switchTo(lineup, ch.url)
    }

    private suspend fun switchTo(lineup: List<LineupGroup>, url: String): Boolean {
        val ch = withContext(Dispatchers.IO) { runCatching { store.channelByUrl(url) }.getOrNull() }
        val order = lineup.indices.sortedBy { i -> if (!lineup[i].special && ch != null && lineup[i].name == ch.group) 0 else if (lineup[i].special) 1 else 2 }
        for (gi in order.filter { lineup[it].special || (ch != null && lineup[it].name == ch.group) }) {
            val list = withContext(Dispatchers.IO) { loadGroup(lineup[gi]) }
            val idx = list.indexOfFirst { it.url == url }
            if (idx >= 0) {
                playExternal(lineup, gi, idx)
                return true
            }
        }
        return false
    }

    fun startChannel(lineup: List<LineupGroup>, ch: Channel) = resume(lineup, LastPlayed(ch.url, ch.group, false))

    fun startOver() {
        val ch = _ui.value.channel ?: return
        val p = ch.tvgId?.let { _nowNext.value[it.lowercase()] }?.current
        if (p == null) _ui.update { it.copy(message = str(R.string.no_programme_information)) } else startCatchup(ch, p)
    }

    fun playPause() = if (_ui.value.vod == null) pauseLive() else togglePause()

    fun resume(lineup: List<LineupGroup>, last: LastPlayed) {
        viewModelScope.launch {
            val gi = lineup.indexOfFirst { if (last.fromFavorites) it.favorites else !it.special && it.name == last.group }
            if (gi < 0) return@launch
            val list = withContext(Dispatchers.IO) { loadGroup(lineup[gi]) }
            val idx = list.indexOfFirst { it.url == last.url }
            if (idx >= 0) start(lineup, gi, idx)
        }
    }

    private var progressJob: Job? = null

    private var vodResumeMs: Long = 0

    fun startVod(p: VodPlayback, startMs: Long, candidates: List<String> = emptyList()) {
        viewModelScope.launch {
            val (settings, global) = withContext(Dispatchers.IO) {
                store.playerSettings() to runCatching { store.globalAudioDelay() }.getOrDefault(GlobalAudioDelay(false, 0))
            }
            previous = null
            stopTimeshift()
            _ui.value = PlayerUi(active = true, settings = settings, globalDelay = global, vod = p, sleepEndsAtMs = _ui.value.sleepEndsAtMs)
            ensureEngine(settings)
            if (candidates.isEmpty()) return@launch playVod(p, startMs)

            _engine.value?.stop()
            _ui.update { it.copy(engine = EngineState(EngineStatus.CONNECTING), message = str(R.string.searching_archive)) }
            var firstError: String? = null
            val found = withContext(Dispatchers.IO) {
                candidates.firstOrNull { c ->
                    try { iptv.originOf(c).let { (stream, playlist) -> probeStream(stream, playlist.orEmpty()) }; true } catch (e: CoreException) { if (firstError == null) firstError = e.message; false }
                }
            }

            if (!_ui.value.active || _ui.value.vod != p) return@launch
            if (found == null) {
                _ui.update { it.copy(engine = EngineState(EngineStatus.FAILED, error = str(R.string.variants_tried, firstError ?: str(R.string.archive_unreachable), candidates.size)), message = null) }
            } else {
                playVod(p.copy(url = found), startMs)
            }
        }
    }

    private fun playVod(p: VodPlayback, startMs: Long, message: String? = null, startPaused: Boolean = false) {
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val engine = _engine.value ?: return@launch
            val prefs = withContext(Dispatchers.IO) {
                runCatching { store.channelPrefs(p.prefsKey) }.getOrDefault(ChannelPrefs(false, 0, null, null))
            }
            val secret = withContext(Dispatchers.IO) { runCatching { store.vodCategoryProtected(p.item.kind, p.item.category) }.getOrDefault(false) }
            _ui.update { it.copy(vod = p, prefs = prefs, channelProtected = secret, canProtect = false, overlay = Overlay.INFO, message = message, paused = startPaused, nextUpSecs = null, nextUpDismissed = false) }
            val src = try {
                prepare(p.url, null, null)
            } catch (e: CoreException) {
                engine.stop()
                _ui.update { it.copy(engine = EngineState(EngineStatus.FAILED, error = e.message)) }
                return@launch
            }
            engine.audioDelayUs = effectiveAudioDelay(prefs.audioDelayMs, _ui.value.globalDelay) * 1000L
            applyTrackPrefs(engine, prefs)
            engine.onEnded = { onVodEnded() }
            engine.play(src, vod = true, startMs = startMs)
            if (startPaused) engine.player.playWhenReady = false
            progressJob?.cancel()
            progressJob = viewModelScope.launch {
                var n = 0
                while (true) {
                    delay(1_000)
                    updateNextUp()
                    if (++n % 15 == 0) saveVodProgress()
                }
            }
        }
    }

    private fun saveVodProgress(ended: Boolean = false) {
        val v = _ui.value.vod ?: return
        if (v.catchup) return
        val p = _engine.value?.player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: 0L
        val pos = if (ended && dur > 0) dur else p.currentPosition
        if (pos <= 0) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { store.vodSaveProgress(v.item, v.episode, pos.toULong(), dur.toULong(), v.nextEpisode) }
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
        playVod(v.copy(episode = next, url = next.url), 0, message = str(R.string.next_episode, next.title))
    }

    private fun updateNextUp() {
        val s = _ui.value
        val v = s.vod ?: return
        val p = _engine.value?.player ?: return
        val dur = p.duration
        val secs = if (v.nextEpisode != null && !s.nextUpDismissed && dur > 0) {
            ((dur - p.currentPosition) / 1000).toInt().takeIf { it in 0..NEXT_UP_SECS }
        } else null
        if (secs != s.nextUpSecs) _ui.update { it.copy(nextUpSecs = secs) }
    }

    fun dismissNextUp() = _ui.update { it.copy(nextUpSecs = null, nextUpDismissed = true) }

    fun nextEpisode() {
        val v = _ui.value.vod ?: return
        val next = v.nextEpisode ?: return
        saveVodProgress()
        playVod(v.copy(episode = next, url = next.url), 0)
    }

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

    var lastClosed: Pair<LineupGroup, String>? = null
        private set

    fun close() {
        stopTimeshift()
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

    private fun playAt(groupIndex: Int, index: Int, preloaded: List<Channel>? = null, message: String? = null, settleMs: Long = 0) {
        stopTimeshift()
        playJob?.cancel()
        playJob = viewModelScope.launch {
            val cur = _ui.value
            val g = cur.lineup.getOrNull(groupIndex) ?: return@launch
            val channels = preloaded
                ?: if (groupIndex == cur.groupIndex && cur.channels.isNotEmpty()) cur.channels
                else withContext(Dispatchers.IO) { loadGroup(g) }
            if (channels.isEmpty()) {
                _ui.update { it.copy(message = str(R.string.group_is_empty)) }
                return@launch
            }
            val idx = index.coerceIn(0, channels.lastIndex)
            if (cur.channel != null && (groupIndex != cur.groupIndex || idx != cur.index)) previous = cur.groupIndex to cur.index
            val ch = channels[idx]
            val prefs = withContext(Dispatchers.IO) {
                runCatching { store.channelPrefs(ch.url) }.getOrDefault(ChannelPrefs(false, 0, null, null))
            }
            val (isProtected, canProtect) = withContext(Dispatchers.IO) {
                runCatching { store.channelProtected(ch.url) }.getOrDefault(false) to (pinIsSet() && pinUnlocked())
            }
            val archived = withContext(Dispatchers.IO) { archiveDays(listOf(ch.url)).any { it > 0 } }
            _ui.update {
                it.copy(
                    groupIndex = groupIndex, channels = channels, index = idx, prefs = prefs,
                    channelProtected = isProtected, canProtect = canProtect, archived = archived,
                    listGroupIndex = groupIndex, listChannels = channels,
                    overlay = if (it.overlay == Overlay.LIST) Overlay.LIST else Overlay.INFO, message = message, paused = false, standby = null,
                )
            }
            refreshNowNext()
            if (settleMs > 0) delay(settleMs)
            launch { watchStandby(ch) }
            playChannel(ch, prefs, g.favorites)
        }
    }

    private suspend fun prepare(url: String, userAgent: String?, referrer: String?) = withContext(Dispatchers.IO) {
        val (stream, playlist) = iptv.originOf(url)
        prepareStream(stream, playlist.orEmpty(), userAgent, referrer)
    }

    private suspend fun watchStandby(ch: Channel) {
        if (!store.isCombined()) return
        val watch = StandbyWatch()
        var left: List<Channel>? = null
        var triedAtMs = 0L
        while (true) {
            delay(1_000)
            val s = _ui.value
            val engine = _engine.value ?: return
            if (s.vod != null) return
            val offline = connectivity?.activeNetwork == null
            if (!iptv.standby || s.paused || s.timeshift != null || s.engine.status == EngineStatus.IDLE || offline) {
                watch.reset()
                continue
            }
            val now = android.os.SystemClock.elapsedRealtime()
            val playing = s.engine.status == EngineStatus.PLAYING && engine.player.playbackState == Player.STATE_READY
            if (!watch.tick(playing, s.engine.status == EngineStatus.FAILED, now.toULong())) continue
            watch.reset()
            if (left == null || now - triedAtMs > STANDBY_RETRY_MS) left = standbyFor(ch, s.standby)
            triedAtMs = now
            val next = left.firstOrNull() ?: continue
            left = left.drop(1)
            val src = try { prepare(next.url, next.userAgent, next.referrer) } catch (_: CoreException) { continue }
            engine.play(src)
            val via = next.group?.let { cachedDisplayName(it).playlist }.orEmpty()
            _ui.update { it.copy(standby = next.takeIf { n -> n.url != ch.url }, message = str(R.string.standby_switched, cachedDisplayName(ch.name).name, via)) }
        }
    }

    private suspend fun standbyFor(ch: Channel, current: Channel?): List<Channel> = withContext(Dispatchers.IO) {
        val others = runCatching { store.standbyChannels(ch.url, iptv.groupVisibility.hiddenGroups()) }.getOrDefault(emptyList())
        when {
            others.isEmpty() -> others
            current == null -> others + ch
            else -> listOf(ch) + others.filter { it.url != current.url }
        }
    }

    private suspend fun playChannel(ch: Channel, prefs: ChannelPrefs, fromFavorites: Boolean) {
        val engine = _engine.value ?: return
        val src = try {
            prepare(ch.url, ch.userAgent, ch.referrer)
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
        }
        delay(RECENT_AFTER_MS)
        withContext(Dispatchers.IO) {
            runCatching { store.addRecent(ch.url) }
            _recent.value = runCatching { store.recentChannels() }.getOrDefault(_recent.value)
        }
    }

    fun playRecent(ch: Channel) {
        viewModelScope.launch {
            val s = _ui.value
            val gi = s.lineup.indexOfFirst { !it.special && it.name == ch.group }
            val list = if (gi < 0) emptyList() else if (gi == s.groupIndex) s.channels else withContext(Dispatchers.IO) { loadGroup(s.lineup[gi]) }
            val idx = list.indexOfFirst { it.url == ch.url }
            when {
                idx >= 0 -> playAt(gi, idx, list)
                else -> {
                    val ri = ensureRecentGroup()
                    val recent = _recent.value
                    val r = recent.indexOfFirst { it.url == ch.url }
                    if (ri >= 0 && r >= 0) playAt(ri, r, recent) else _ui.update { it.copy(message = str(R.string.channel_is_no_longer_in)) }
                }
            }
        }
    }

    fun showRecentList() {
        val ri = ensureRecentGroup()
        if (ri < 0) {
            _ui.update { it.copy(message = str(R.string.no_history_yet)) }
            return
        }
        _ui.update { it.copy(overlay = Overlay.LIST, listGroupIndex = ri, listChannels = _recent.value) }
        refreshNowNext()
    }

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

    fun zap(delta: Int) {
        val s = _ui.value
        if (s.channels.isEmpty()) return
        val d = if (s.settings.reverseZapping) -delta else delta
        val now = SystemClock.elapsedRealtime()
        val settle = if (now - lastZapMs < FAST_ZAP_MS) FAST_ZAP_MS else 0L
        lastZapMs = now
        playAt(s.groupIndex, Math.floorMod(s.index + d, s.channels.size), settleMs = settle)
    }

    fun lastChannel() {
        val (g, i) = previous ?: run {
            _ui.update { it.copy(message = str(R.string.no_last_channel_yet)) }
            return
        }
        playAt(g, i)
    }

    fun playFromList(index: Int) {
        val s = _ui.value

        playAt(s.listGroupIndex, index, s.listChannels)
        showOverlay(Overlay.INFO)
    }

    fun playFromGuide(index: Int) {
        val s = _ui.value
        playAt(s.groupIndex, index)
        showOverlay(Overlay.INFO)
    }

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
        viewModelScope.launch {
            val pos = withContext(Dispatchers.IO) {
                runCatching { store.locateNumber(n, numbered.map { it.value.name }, numbered.map { it.value.count.toUInt() }) }.getOrNull()
            }
            if (pos == null) {
                _ui.update { it.copy(message = str(R.string.channel_does_not_exist, n)) }
                return@launch
            }
            playAt(numbered[pos.groupIndex.toInt()].index, pos.index.toInt())
        }
    }

    fun showOverlay(o: Overlay) {
        _ui.update {
            if (o == Overlay.LIST) it.copy(overlay = o, listGroupIndex = it.groupIndex, listChannels = it.channels)
            else it.copy(overlay = o)
        }
    }

    fun hideOverlay() = _ui.update { it.copy(overlay = Overlay.NONE, message = null) }

    fun clearMessage() = _ui.update { it.copy(message = null) }

    fun toggleStats() = _ui.update { it.copy(showStats = !it.showStats) }

    fun changeAudioDelay(steps: Int) {
        val g = _ui.value.globalDelay
        if (g.enabled) updateGlobalDelay(g.copy(ms = clampAudioDelay(g.ms + steps * AUDIO_DELAY_STEP_MS)))
        else updatePrefs { it.copy(audioDelayMs = clampAudioDelay(it.audioDelayMs + steps * AUDIO_DELAY_STEP_MS)) }
    }

    fun resetAudioDelay() {
        val g = _ui.value.globalDelay
        if (g.enabled) updateGlobalDelay(g.copy(ms = 0)) else updatePrefs { it.copy(audioDelayMs = 0) }
    }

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

    fun toggleProtect() {
        val ch = _ui.value.channel ?: return
        viewModelScope.launch {
            val (was, now) = withContext(Dispatchers.IO) {
                runCatching {
                    val before = store.channelProtected(ch.url)
                    store.setChannelProtected(ch.url, !before)
                    before to store.channelProtected(ch.url)
                }.getOrNull()
            } ?: return@launch
            val name = cachedDisplayName(ch.name).name
            _ui.update {
                it.copy(
                    channelProtected = now,
                    message = when {
                        now && was -> str(R.string.pin_channel_via_group)
                        now -> str(R.string.pin_channel_protected, name)
                        else -> str(R.string.pin_channel_unprotected, name)
                    },
                )
            }
        }
    }

    fun toggleFavoriteOf(ch: Channel) {
        viewModelScope.launch {
            val now = withContext(Dispatchers.IO) {
                runCatching {
                    val p = store.channelPrefs(ch.url)
                    store.setChannelPrefs(ch.url, p.copy(favorite = !p.favorite))
                    !p.favorite
                }.getOrNull()
            } ?: return@launch
            val name = cachedDisplayName(ch.name).name
            val text = if (now) str(R.string.added_to_favourites, name) else str(R.string.removed_from_favourites, name)
            _ui.update {
                it.copy(
                    prefs = if (it.channel?.url == ch.url) it.prefs.copy(favorite = now) else it.prefs,
                    message = text,
                    success = text.takeIf { now },
                )
            }
        }
    }

    private fun updatePrefs(change: (ChannelPrefs) -> ChannelPrefs) {
        val s = _ui.value

        val key = s.vod?.prefsKey ?: s.channel?.url ?: return
        val next = change(s.prefs)
        _ui.update { it.copy(prefs = next) }
        _engine.value?.audioDelayUs = effectiveAudioDelay(next.audioDelayMs, s.globalDelay) * 1000L
        prefsJob?.cancel()
        prefsJob = viewModelScope.launch {
            delay(300)
            withContext(Dispatchers.IO) { runCatching { store.setChannelPrefs(key, next) } }
        }
    }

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

    fun cycleAspect() = updateSettings(false) { it.copy(aspectMode = AspectMode.next(it.aspectMode.toInt()).toUByte()) }
    fun toggleDecoder() = updateSettings(true) { it.copy(preferSoftwareDecoder = !it.preferSoftwareDecoder) }
    fun cycleBuffer() = updateSettings(true) { it.copy(bufferProfile = ((it.bufferProfile.toInt() + 1) % 3).toUByte()) }
    fun toggleMatchFrameRate() = updateSettings(false) { it.copy(matchFrameRate = !it.matchFrameRate) }
    fun toggleReverse() = updateSettings(false) { it.copy(reverseZapping = !it.reverseZapping) }
    fun toggleResume() = updateSettings(false) { it.copy(resumeLastChannel = !it.resumeLastChannel) }

    fun setSleep(minutes: Int) {
        sleepJob?.cancel()
        sleepJob = null
        if (minutes <= 0) {
            _ui.update { it.copy(sleepEndsAtMs = null) }
            return
        }
        _ui.update { it.copy(sleepEndsAtMs = System.currentTimeMillis() + minutes * 60_000L) }
        sleepJob = viewModelScope.launch {
            delay(minutes * 60_000L)
            close()
        }
    }

    fun retry() {
        val s = _ui.value
        if (s.vod != null) playVod(s.vod, _engine.value?.player?.currentPosition ?: 0L) else playAt(s.groupIndex, s.index)
    }

    fun onAppStop() {
        val e = _engine.value ?: return
        stoppedInBackground = true
        pausedInBackground = _ui.value.paused

        stopTimeshift()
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
        if (s.active && s.vod != null) playVod(s.vod, vodResumeMs, startPaused = pausedInBackground)
        else if (s.active) playAt(s.groupIndex, s.index)
    }

    override fun onCleared() {
        close()
    }
}

internal fun IntRange.intersectRange(from: Int, to: Int): IntRange = maxOf(first, from)..minOf(last, to)
