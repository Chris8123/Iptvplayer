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
import de.iptvplayer.app.player.PlayerViewModel
import de.iptvplayer.app.ui.MainViewModel
import de.iptvplayer.app.ui.VodViewModel

class MainActivity : ComponentActivity() {
    private val viewModel: MainViewModel by viewModels()
    private val playerViewModel: PlayerViewModel by viewModels()
    private val vodViewModel: VodViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Ab Android 15 ist Edge-to-Edge Pflicht; überall gleich behandeln und
        // die Ränder in Compose per safeDrawingPadding freihalten (Statusleisten-Bug).
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        bindHomeAssistant(viewModel, playerViewModel)
        if (savedInstanceState == null) (application as IptvApp).updater.checkOnStart()
        // Andere Playlist aktiv: Oberfläche mit frischen ViewModels neu aufbauen.
        lifecycleScope.launch {
            viewModel.restart.first { it }
            startActivity(Intent(this@MainActivity, MainActivity::class.java))
            finish()
        }
        setContent {
            AppTheme {
                androidx.compose.foundation.layout.Box {
                    AppRoot(viewModel, playerViewModel, vodViewModel)
                    NoticeOverlay((application as IptvApp).homeAssistant)
                }
            }
        }
    }
}
