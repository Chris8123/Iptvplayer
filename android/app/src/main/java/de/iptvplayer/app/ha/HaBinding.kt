package de.iptvplayer.app.ha

import android.content.Context
import android.media.AudioManager
import android.widget.Toast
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
    // Lautstärke hat keinen eigenen Flow: nach Befehlen und alle 30 s neu einlesen.
    val volumeTick = MutableStateFlow(0)

    lifecycleScope.launch {
        repeatOnLifecycle(Lifecycle.State.STARTED) {
            ha.commands.collect {
                execute(it, app, vm, player, audio)
                volumeTick.value++
            }
        }
    }
    lifecycleScope.launch {
        combine(player.ui, player.nowNext, volumeTick) { ui, nn, _ -> stateOf(ui, nn, audio) }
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
                val min = ((r.start - System.currentTimeMillis() / 1000) / 60).coerceAtLeast(0)
                val text = if (min > 0) "Gleich auf ${r.channel}: ${r.title} (in $min Min.)" else "Jetzt auf ${r.channel}: ${r.title}"
                Toast.makeText(this@bindHomeAssistant, text, Toast.LENGTH_LONG).show()
            }
            volumeTick.value++
            delay(30_000)
        }
    }
}

private fun stateOf(ui: PlayerUi, nowNext: Map<String, NowNext>, audio: AudioManager): HaState {
    val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
    val volume = (audio.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max).coerceIn(0, 100).toUByte()
    if (!ui.active) return HaState("idle", null, null, null, null, volume)
    val status = when {
        ui.paused -> "paused"
        ui.engine.status == EngineStatus.PLAYING -> "playing"
        ui.engine.status == EngineStatus.FAILED -> "error"
        ui.engine.status == EngineStatus.IDLE -> "idle"
        else -> "buffering"
    }
    val vod = ui.vod
    if (vod != null) return HaState(status, null, null, null, vod.episode?.title ?: vod.item.name, volume)
    val ch = ui.channel
    val programme = ch?.tvgId?.let { nowNext[it.lowercase()]?.current?.title }
    return HaState(status, ch?.let { displayName(it.name).name }, ui.numberOf(ui.groupIndex, ui.index)?.toUInt(), programme, null, volume)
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
        is HaCommand.Volume -> {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (cmd.percent.toInt() * max + 50) / 100, 0)
        }
    }
}
