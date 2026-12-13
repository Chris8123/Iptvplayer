package de.iptvplayer.app.ha

import android.content.Context
import android.graphics.BitmapFactory
import android.media.AudioManager
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.player.EngineStatus
import de.iptvplayer.app.player.LineupGroup
import de.iptvplayer.app.player.PlayerUi
import de.iptvplayer.app.player.PlayerViewModel
import de.iptvplayer.app.ui.MainViewModel
import de.iptvplayer.app.ui.UiState
import de.iptvplayer.app.ui.buildLineup
import de.iptvplayer.app.ui.groupKey
import de.iptvplayer.core.HaCommand
import de.iptvplayer.core.HaState
import de.iptvplayer.core.NowNext
import de.iptvplayer.core.WatchStats
import de.iptvplayer.core.haFetchImage
import de.iptvplayer.core.displayName
import de.iptvplayer.core.locateChannelNumber
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Erinnerung so viele Sekunden vor Beginn auslösen. */
private const val REMINDER_LEAD_SECS = 120u

/**
 * Verbindet Home Assistant mit der laufenden App: Befehle ausführen (nur im Vordergrund),
 * Zustand melden, fällige Erinnerungen auslösen.
 */
@OptIn(FlowPreview::class)
fun ComponentActivity.bindHomeAssistant(vm: MainViewModel, player: PlayerViewModel) {
    val app = application as IptvApp
    val ha = app.homeAssistant
    val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    // Lautstärke und Fortschritt haben keinen eigenen Flow: nach Befehlen und alle 30 s neu einlesen.
    val volumeTick = MutableStateFlow(0)
    // Verbindung zum Anbieter: letzter bekannter Stand (spielt = ok, Fehler = getrennt).
    val providerOk = MutableStateFlow<Boolean?>(null)
    val watch = MutableStateFlow<WatchStats?>(null)

    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            var noticeJob: kotlinx.coroutines.Job? = null
            ha.commands.collect {
                if (it is HaCommand.Notify) {
                    // Bild laden darf andere Befehle nicht aufhalten; ein neuer Hinweis ersetzt den alten.
                    noticeJob?.cancel()
                    noticeJob = launch { showNotice(it, app) }
                    return@collect
                }
                execute(it, app, vm, player, audio)
                volumeTick.value++
            }
        }
    }
    lifecycleScope.launch {
        player.ui.collect {
            when (it.engine.status) {
                EngineStatus.PLAYING -> providerOk.value = true
                EngineStatus.FAILED -> providerOk.value = false
                else -> {}
            }
        }
    }
    lifecycleScope.launch {
        combine(player.ui, player.nowNext, volumeTick, providerOk, watch) { ui, nn, _, ok, w ->
            stateOf(ui, nn, audio, player.engine.value?.player, ok, w)
        }
            .distinctUntilChanged()
            .debounce(500)
            .collect { ha.publish(it) }
    }
    lifecycleScope.launch {
        while (true) {
            val due = withContext(Dispatchers.IO) {
                runCatching { app.playlistStore.takeDueReminders(System.currentTimeMillis() / 1000, REMINDER_LEAD_SECS) }.getOrDefault(emptyList())
            }
            for (r in due) {
                ha.publishReminder(r.title, r.channel, r.start)
                // Pop-up mit „Jetzt umschalten“ (auch ohne Home Assistant).
                player.showReminder(r)
            }
            // Sehdauer: nur wenn wirklich etwas läuft (nicht pausiert, nicht im Fehler).
            val ui = player.ui.value
            val day = localEpochDay()
            val name = when {
                !ui.active || ui.paused || ui.engine.status != EngineStatus.PLAYING -> null
                ui.vod != null -> ""
                else -> ui.channel?.let { displayName(it.name).name }
            }
            watch.value = withContext(Dispatchers.IO) {
                runCatching {
                    if (name != null) app.playlistStore.addWatchTime(day, name, WATCH_TICK_SECS)
                    app.playlistStore.watchStats(day)
                }.getOrNull()
            }
            volumeTick.value++
            delay(WATCH_TICK_SECS.toLong() * 1000)
        }
    }
}

private const val WATCH_TICK_SECS = 30u

/** Lokaler Kalendertag (Tage seit 1970) für die Sehdauer pro Tag. */
private fun localEpochDay(): Long {
    val now = System.currentTimeMillis()
    return (now + java.util.TimeZone.getDefault().getOffset(now)) / 86_400_000L
}

private fun stateOf(
    ui: PlayerUi, nowNext: Map<String, NowNext>, audio: AudioManager, exo: androidx.media3.common.Player?,
    providerOk: Boolean?, watch: WatchStats?,
): HaState {
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val volume = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max).coerceIn(0, 100).toUByte()
    val base = HaState(
        status = "idle", channel = null, channelNumber = null, programme = null, title = null, volume = volume,
        logo = null, positionSecs = null, durationSecs = null, providerOk = providerOk,
        watchMinutesToday = ((watch?.todaySecs ?: 0uL) / 60uL).toUInt(), favouriteChannel = watch?.favourite,
    )
    if (!ui.active) return base
    val status = when {
        ui.paused -> "paused"
        ui.engine.status == EngineStatus.PLAYING -> "playing"
        ui.engine.status == EngineStatus.FAILED -> "error"
        ui.engine.status == EngineStatus.IDLE -> "idle"
        else -> "buffering"
    }
    val vod = ui.vod
    if (vod != null) {
        val dur = exo?.duration?.takeIf { it > 0 }
        val pos = exo?.currentPosition?.coerceAtLeast(0)
        return base.copy(
            status = status, title = vod.episode?.title ?: vod.item.name, logo = vod.item.poster,
            positionSecs = pos?.takeIf { dur != null }?.let { (it / 1000).toUInt() }, durationSecs = dur?.let { (it / 1000).toUInt() },
        )
    }
    val ch = ui.channel
    val current = ch?.tvgId?.let { nowNext[it.lowercase()]?.current }
    val now = System.currentTimeMillis() / 1000
    val running = current?.takeIf { now in it.start until it.stop }
    return base.copy(
        status = status, channel = ch?.let { displayName(it.name).name }, channelNumber = ui.numberOf(ui.groupIndex, ui.index)?.toUInt(),
        programme = current?.title, logo = ch?.logo,
        positionSecs = running?.let { (now - it.start).toUInt() }, durationSecs = running?.let { (it.stop - it.start).toUInt() },
    )
}

/** Senderliste wie in der Übersicht (Favoriten + sichtbare Gruppen). */
private fun lineupOf(vm: MainViewModel, player: PlayerViewModel): List<LineupGroup>? {
    val ui = player.ui.value
    if (ui.active && ui.vod == null && ui.lineup.isNotEmpty()) return ui.lineup
    val s = vm.state.value as? UiState.Ready ?: return null
    return buildLineup(s.groups.filter { groupKey(it.name) !in s.hidden }, s.favoritesCount, s.recentCount)
}

private suspend fun execute(cmd: HaCommand, app: IptvApp, vm: MainViewModel, player: PlayerViewModel, audio: AudioManager) {
    val ui = player.ui.value
    when (cmd) {
        is HaCommand.ChannelNumber -> {
            val lineup = lineupOf(vm, player) ?: return
            val numbered = lineup.withIndex().filter { !it.value.special }
            val pos = locateChannelNumber(numbered.map { it.value.count.toUInt() }, cmd.number) ?: return
            player.playExternal(lineup, numbered[pos.groupIndex.toInt()].index, pos.index.toInt())
        }
        is HaCommand.ChannelName -> {
            val lineup = lineupOf(vm, player) ?: return
            val numbered = lineup.withIndex().filter { !it.value.special }
            val pos = withContext(Dispatchers.IO) {
                runCatching { app.playlistStore.findChannel(cmd.name, numbered.map { it.value.name }) }.getOrNull()
            } ?: return
            player.playExternal(lineup, numbered[pos.groupIndex.toInt()].index, pos.index.toInt())
        }
        HaCommand.PlayPause -> if (ui.active) player.togglePause()
        HaCommand.Stop -> if (ui.active) player.close()
        HaCommand.NextChannel -> when {
            ui.vod != null -> player.nextEpisode()
            ui.active -> player.zap(1)
        }
        HaCommand.PreviousChannel -> if (ui.active && ui.vod == null) player.zap(-1)
        is HaCommand.Notify -> showNotice(cmd, app)
        is HaCommand.Volume -> {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (cmd.percent.toInt() * max + 50) / 100, 0)
        }
    }
}

private suspend fun showNotice(cmd: HaCommand.Notify, app: IptvApp) {
    val broker = app.homeAssistant.settings().host
    val image = cmd.imageUrl?.let { url ->
        withContext(Dispatchers.IO) { runCatching { decodeNoticeImage(haFetchImage(url, broker)) }.getOrNull() }
    }
    app.homeAssistant.showNotice(HaNotice(cmd.title, cmd.message, image, cmd.seconds.toInt(), System.nanoTime()))
}

/** Bild verkleinert dekodieren (höchstens ~1280 px), damit große Kamerabilder keinen Speicher fressen. */
private fun decodeNoticeImage(bytes: ByteArray): android.graphics.Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= 1280 || bounds.outHeight / (sample * 2) >= 1280) sample *= 2
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
}
