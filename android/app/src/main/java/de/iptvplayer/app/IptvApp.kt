package de.iptvplayer.app

import androidx.core.net.toUri
import android.app.Application
import de.iptvplayer.app.data.SecureStore
import de.iptvplayer.app.ha.HomeAssistant
import de.iptvplayer.app.update.AppUpdater
import de.iptvplayer.app.ui.AppColors
import de.iptvplayer.app.ui.ThemeVariant
import de.iptvplayer.core.GroupVisibility
import de.iptvplayer.core.LogoCache
import de.iptvplayer.core.PlaylistKind
import de.iptvplayer.core.PlaylistRegistry
import de.iptvplayer.core.PlaylistStore
import de.iptvplayer.core.xtreamLogin
import java.io.File

class IptvApp : Application() {
    val secureStore by lazy { SecureStore(this) }

    /** Eingerichtete Playlists (Name, Art, aktive); die Quellen liegen verschlüsselt im SecureStore. */
    val playlists by lazy { PlaylistRegistry(File(filesDir, "playlists.json").path) }

    /**
     * Daten der aktiven Playlist. Jede Playlist hat eigene Datenbanken (Sender, EPG, Filme/Serien)
     * und eigene ausgeblendete Gruppen. Erster Zugriff nur aus einem Hintergrund-Thread.
     */
    private class Session(val id: UInt?, val store: PlaylistStore, val groups: GroupVisibility, val movies: GroupVisibility, val series: GroupVisibility)

    @Volatile private var session: Session? = null

    private fun session(): Session = session ?: synchronized(this) {
        session ?: run {
            migrateSinglePlaylist()
            openSession(playlists.active()?.id)
        }.also { session = it }
    }

    private fun openSession(id: UInt?): Session {
        val data = dataDir(id)
        val prefs = prefsDir(id)
        return Session(
            id,
            PlaylistStore(File(data, "playlist.db").path),
            GroupVisibility(File(prefs, "hidden_groups.txt").path),
            GroupVisibility(File(prefs, "hidden_movie_categories.txt").path),
            GroupVisibility(File(prefs, "hidden_series_categories.txt").path),
        )
    }

    /** Datenbanken einer Playlist (ohne Backup). `null` = noch keine eingerichtet. */
    fun dataDir(id: UInt?) = File(noBackupFilesDir, "playlists/${id ?: 0u}").apply { mkdirs() }
    private fun prefsDir(id: UInt?) = File(filesDir, "playlists/${id ?: 0u}").apply { mkdirs() }

    /** Live-TV-Liste der aktiven Playlist (SQLite im Rust-Kern). */
    val playlistStore: PlaylistStore get() = session().store

    /** Ausgeblendete Live-TV-Gruppen bzw. Film-/Serien-Kategorien der aktiven Playlist. */
    val groupVisibility: GroupVisibility get() = session().groups
    val movieVisibility: GroupVisibility get() = session().movies
    val seriesVisibility: GroupVisibility get() = session().series

    /** Quelle der aktiven Playlist (URL oder `content://`-Datei), `null` = keine. */
    fun playlistUrl(): String? = session().id?.let(secureStore::loadPlaylistSource)

    /** Andere Playlist aktiv schalten (danach startet die Oberfläche neu). */
    fun activate(id: UInt?) = synchronized(this) {
        id?.let(playlists::setActive)
        session = openSession(playlists.active()?.id)
    }

    /** Playlist samt Daten und gespeicherter Quelle löschen. */
    fun deletePlaylist(id: UInt) {
        val src = secureStore.loadPlaylistSource(id)
        secureStore.removePlaylistSource(id)
        src?.let(::releaseFileIfUnused)
        playlists.remove(id)
        if (session?.id == id) activate(null)
        dataDir(id).deleteRecursively()
        prefsDir(id).deleteRecursively()
    }

    /** Lesezugriff auf eine gewählte Datei freigeben, wenn keine Playlist sie mehr nutzt. */
    fun releaseFileIfUnused(source: String) {
        if (!source.startsWith("content://")) return
        if (playlists.list().any { secureStore.loadPlaylistSource(it.id) == source }) return
        runCatching { contentResolver.releasePersistableUriPermission(source.toUri(), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    /**
     * Bis 0.9.x gab es genau eine Playlist (Dateien direkt im App-Ordner). Beim ersten Start
     * der neuen Version wird sie zur Playlist 1: Dateien verschieben, Quelle umschlüsseln.
     */
    private fun migrateSinglePlaylist() {
        if (playlists.list().isNotEmpty()) return
        val url = secureStore.loadLegacyPlaylistUrl() ?: return
        val entry = playlists.add("Meine Playlist", if (xtreamLogin(url) != null) PlaylistKind.XTREAM else PlaylistKind.URL)
        val data = dataDir(entry.id)
        noBackupFilesDir.listFiles { f -> f.isFile && f.name.startsWith("playlist.db") }?.forEach { it.renameTo(File(data, it.name)) }
        val prefs = prefsDir(entry.id)
        for (n in listOf("hidden_groups.txt", "hidden_movie_categories.txt", "hidden_series_categories.txt")) {
            File(filesDir, n).takeIf { it.exists() }?.renameTo(File(prefs, n))
        }
        secureStore.savePlaylistSource(entry.id, url)
        playlists.setActive(entry.id)
        secureStore.removeLegacyPlaylistUrl()
    }

    /** Logo-Cache im Rust-Kern (Download, Prüfung, Plattencache). */
    val logoCache by lazy { LogoCache(File(cacheDir, "logos").path) }

    /** Home Assistant über MQTT (standardmäßig aus). */
    val homeAssistant by lazy { HomeAssistant(this, secureStore) }

    /** App-Update über GitHub Releases. */
    val updater by lazy { AppUpdater(this) }

    fun setTheme(variant: ThemeVariant) {
        AppColors.variant = variant
        getSharedPreferences("ui", MODE_PRIVATE).edit().putString("theme", variant.id).apply()
    }

    override fun onCreate() {
        super.onCreate()
        AppColors.variant = ThemeVariant.fromId(getSharedPreferences("ui", MODE_PRIVATE).getString("theme", null))
        // Keystore + Verbindungsaufbau nicht im Main-Thread.
        Thread({ homeAssistant.restart() }, "ha-start").start()
    }
}
