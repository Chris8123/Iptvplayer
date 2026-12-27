package de.iptvplayer.app

import de.iptvplayer.app.player.DisplaySwitch
import android.view.KeyEvent
import androidx.annotation.RequiresApi
import de.iptvplayer.app.player.bindMediaSession
import de.iptvplayer.app.player.Overlay
import de.iptvplayer.app.player.EngineStatus
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import android.util.Rational
import android.os.Build
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.content.Context
import android.app.PictureInPictureParams
import android.os.SystemClock
import android.content.Intent
import android.os.Bundle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import de.iptvplayer.app.ha.bindHomeAssistant
import de.iptvplayer.app.ui.AppRoot
import de.iptvplayer.app.ui.AppTheme
import de.iptvplayer.app.ui.NoticeOverlay
import de.iptvplayer.app.ui.UpdateDialog
import de.iptvplayer.app.ui.rememberUpdater
import de.iptvplayer.app.player.PlayerViewModel
import de.iptvplayer.app.ui.MainViewModel
import de.iptvplayer.app.ui.VodViewModel

private const val PIN_RELOCK_MS = 10 * 60_000L

fun Context.isTv(): Boolean =
    (resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION

private val HALT_KEYS = setOf(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_STOP)

class MainActivity : ComponentActivity() {
    private var stoppedAt = 0L
    private var menuAnswered = false
    private val viewModel: MainViewModel by viewModels()
    private val playerViewModel: PlayerViewModel by viewModels()
    private val vodViewModel: VodViewModel by viewModels()
    private val mediaViewModel: de.iptvplayer.app.media.MediaViewModel by viewModels()

    override fun onStart() {
        super.onStart()
        val app = application as IptvApp
        app.windows.opened()
        app.homeAssistant.setVisible(true)
        relockPin()
        (application as IptvApp).updater.checkOnStart()
    }

    override fun onStop() {
        super.onStop()
        val app = application as IptvApp
        app.windows.closed()
        app.homeAssistant.setVisible(app.visible)
        stoppedAt = SystemClock.elapsedRealtime()
        ReminderAlarms.schedule(app)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode in HALT_KEYS && DisplaySwitch.settling()) return true
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) menuAnswered = (application as IptvApp).homeAssistant.answer()
            if (menuAnswered) return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        val ui = playerViewModel.ui.value
        val playing = ui.active && !ui.paused && ui.engine.status == EngineStatus.PLAYING
        if (Build.VERSION.SDK_INT < 26 || isTv() || !playing || ui.channelProtected || ui.overlay == Overlay.GUIDE) return
        runCatching { enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational(16, 9)).build()) }
    }

    @RequiresApi(26)
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        playerViewModel.pictureInPicture.value = isInPictureInPictureMode
    }

    private fun relockPin() {
        if (stoppedAt == 0L || SystemClock.elapsedRealtime() - stoppedAt < PIN_RELOCK_MS) return
        if (!viewModel.pinIsSet.value || !viewModel.pinIsUnlocked.value) return
        if (playerViewModel.ui.value.channelProtected) playerViewModel.close()
        viewModel.lockPin()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (isTv()) requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        bindHomeAssistant(viewModel, playerViewModel)
        bindMediaSession(playerViewModel)

        lifecycleScope.launch {
            viewModel.restart.first { it }
            startActivity(Intent(this@MainActivity, MainActivity::class.java))
            finish()
        }
        setContent {
            AppTheme {
                androidx.compose.foundation.layout.Box {
                    AppRoot(viewModel, playerViewModel, vodViewModel, mediaViewModel)
                    val pip by playerViewModel.pictureInPicture.collectAsStateWithLifecycle()
                    if (!pip) {
                        NoticeOverlay((application as IptvApp).homeAssistant, playerViewModel)
                        UpdateDialog(rememberUpdater())
                    }
                }
            }
        }
    }
}
