package de.iptvplayer.app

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

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val playerViewModel: PlayerViewModel by viewModels()
    private val vodViewModel: VodViewModel by viewModels()
    private val mediaViewModel: de.iptvplayer.app.media.MediaViewModel by viewModels()

    override fun onStart() {
        super.onStart()
        (application as IptvApp).updater.checkOnStart()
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
