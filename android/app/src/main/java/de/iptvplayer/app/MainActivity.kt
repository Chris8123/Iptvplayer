package de.iptvplayer.app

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

class MainActivity : ComponentActivity() {
    private var stoppedAt = 0L
    private val viewModel: MainViewModel by viewModels()
    private val playerViewModel: PlayerViewModel by viewModels()
    private val vodViewModel: VodViewModel by viewModels()
    private val mediaViewModel: de.iptvplayer.app.media.MediaViewModel by viewModels()

    override fun onStart() {
        super.onStart()
        val app = application as IptvApp
        app.visible = true
        relockPin()
        (application as IptvApp).updater.checkOnStart()
    }

    override fun onStop() {
        super.onStop()
        val app = application as IptvApp
        app.visible = false
        stoppedAt = SystemClock.elapsedRealtime()
        ReminderAlarms.schedule(app)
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
        bindHomeAssistant(viewModel, playerViewModel)

        lifecycleScope.launch {
            viewModel.restart.first { it }
            startActivity(Intent(this@MainActivity, MainActivity::class.java))
            finish()
        }
        setContent {
            AppTheme {
                androidx.compose.foundation.layout.Box {
                    AppRoot(viewModel, playerViewModel, vodViewModel, mediaViewModel)
                    NoticeOverlay((application as IptvApp).homeAssistant)
                    UpdateDialog(rememberUpdater())
                }
            }
        }
    }
}
