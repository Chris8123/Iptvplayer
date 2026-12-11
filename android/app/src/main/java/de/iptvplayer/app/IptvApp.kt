package de.iptvplayer.app

import android.app.Application
import de.iptvplayer.app.data.SecureStore
import de.iptvplayer.app.ha.HomeAssistant
import de.iptvplayer.app.update.AppUpdater
import de.iptvplayer.core.GroupVisibility
import de.iptvplayer.core.LogoCache
import de.iptvplayer.core.PlaylistStore
import java.io.File

class IptvApp : Application() {
    val secureStore by lazy { SecureStore(this) }

    /** Ausgeblendete Live-TV-Gruppen, persistent im Rust-Kern. */
    val groupVisibility by lazy { GroupVisibility(File(filesDir, "hidden_groups.txt").path) }

    /** Ausgeblendete Film- und Serien-Kategorien. */
    val movieVisibility by lazy { GroupVisibility(File(filesDir, "hidden_movie_categories.txt").path) }
    val seriesVisibility by lazy { GroupVisibility(File(filesDir, "hidden_series_categories.txt").path) }

    /** Live-TV-Liste als SQLite-Datenbank im Rust-Kern. Erster Zugriff nur aus einem Hintergrund-Thread. */
    val playlistStore by lazy { PlaylistStore(File(noBackupFilesDir, "playlist.db").path) }

    /** Logo-Cache im Rust-Kern (Download, Prüfung, Plattencache). */
    val logoCache by lazy { LogoCache(File(cacheDir, "logos").path) }

    /** Home Assistant über MQTT (standardmäßig aus). */
    val homeAssistant by lazy { HomeAssistant(this, secureStore) }

    /** App-Update über GitHub Releases. */
    val updater by lazy { AppUpdater(this) }

    override fun onCreate() {
        super.onCreate()
        // Keystore + Verbindungsaufbau nicht im Main-Thread.
        Thread({ homeAssistant.restart() }, "ha-start").start()
    }
}
