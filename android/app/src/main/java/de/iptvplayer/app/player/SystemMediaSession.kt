package de.iptvplayer.app.player

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import de.iptvplayer.app.ui.cachedDisplayName
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

internal interface MediaActions {
    fun play()
    fun pause()
    fun next()
    fun previous()
    fun stop()
}

internal class SystemMediaSession(context: Context, actions: MediaActions) {
    private val session = MediaSession(context, "Fernvio").apply {
        setCallback(object : MediaSession.Callback() {
            override fun onPlay() = actions.play()
            override fun onPause() {
                if (!DisplaySwitch.settling()) actions.pause()
            }

            override fun onSkipToNext() = actions.next()
            override fun onSkipToPrevious() = actions.previous()

            override fun onStop() {
                if (!DisplaySwitch.settling()) actions.stop()
            }
        })
    }

    fun update(active: Boolean, playing: Boolean, title: String?) {
        val state = if (!active) PlaybackState.STATE_NONE else if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS,
                )
                .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 1f)
                .build(),
        )
        session.setMetadata(MediaMetadata.Builder().putString(MediaMetadata.METADATA_KEY_TITLE, title.orEmpty()).build())
        session.isActive = active
    }

    fun release() = session.release()
}

private data class SessionState(val active: Boolean, val playing: Boolean, val title: String?)

internal fun PlayerViewModel.sessionActions() = object : MediaActions {
    override fun play() {
        if (ui.value.active && ui.value.paused) playPause()
    }

    override fun pause() {
        if (ui.value.active && !ui.value.paused) playPause()
    }

    override fun next() {
        if (!ui.value.active) return
        if (ui.value.vod != null) nextEpisode() else zap(1)
    }

    override fun previous() {
        if (ui.value.active && ui.value.vod == null) zap(-1)
    }

    override fun stop() {
        if (ui.value.active) close()
    }
}

internal fun ComponentActivity.bindMediaSession(player: PlayerViewModel) {
    val session = SystemMediaSession(this, player.sessionActions())
    lifecycleScope.launch {
        try {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                try {
                    player.ui.map(::sessionState).distinctUntilChanged().collect { session.update(it.active, it.playing, it.title) }
                } finally {
                    session.update(active = false, playing = false, title = null)
                }
            }
        } finally {
            session.release()
        }
    }
}

private fun sessionState(ui: PlayerUi): SessionState {
    val title = ui.vod?.let { it.episode?.title ?: it.item.name } ?: ui.channel?.let { cachedDisplayName(it.name).name }
    return SessionState(ui.active, !ui.paused && ui.engine.status != EngineStatus.FAILED, title.takeUnless { ui.channelProtected })
}
