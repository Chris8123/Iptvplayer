package de.iptvplayer.app

import java.util.concurrent.atomic.AtomicBoolean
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
import de.iptvplayer.core.pinInit
import de.iptvplayer.core.xtreamLogin
import java.io.File

class IptvApp : Application() {
    val secureStore by lazy { SecureStore(this) }

    val playlists by lazy { PlaylistRegistry(File(filesDir, "playlists.json").path) }

    private class Session(val id: UInt?, val store: PlaylistStore, val groups: GroupVisibility, val movies: GroupVisibility, val series: GroupVisibility)

    @Volatile private var session: Session? = null

    private fun session(): Session = session ?: synchronized(this) {
        session ?: run {
            migrateSinglePlaylist()
            openSession(playlists.active()?.id)
        }.also { session = it }
    }

    private fun openSession(id: UInt?): Session {
        pinInit(File(noBackupFilesDir, "pin.json").path)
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

    fun dataDir(id: UInt?) = File(noBackupFilesDir, "playlists/${id ?: 0u}").apply { mkdirs() }
    fun prefsDir(id: UInt?) = File(filesDir, "playlists/${id ?: 0u}").apply { mkdirs() }

    val playlistStore: PlaylistStore get() = session().store

    val groupVisibility: GroupVisibility get() = session().groups
    val movieVisibility: GroupVisibility get() = session().movies
    val seriesVisibility: GroupVisibility get() = session().series

    fun playlistUrl(): String? = session().id?.let(secureStore::loadPlaylistSource)

    fun playlistSourceUnreadable(): Boolean = session().id?.let(secureStore::hasPlaylistSource) == true

    fun activate(id: UInt?) = synchronized(this) {
        id?.let(playlists::setActive)
        session = openSession(playlists.active()?.id)
    }

    fun deletePlaylist(id: UInt) {
        val src = secureStore.loadPlaylistSource(id)
        secureStore.removePlaylistSource(id)
        src?.let(::releaseFileIfUnused)
        playlists.remove(id)
        if (session?.id == id) activate(null)
        dataDir(id).deleteRecursively()
        prefsDir(id).deleteRecursively()
    }

    fun releaseFileIfUnused(source: String) {
        if (!source.startsWith("content://")) return
        if (playlists.list().any { secureStore.loadPlaylistSource(it.id) == source }) return
        runCatching { contentResolver.releasePersistableUriPermission(source.toUri(), android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun migrateSinglePlaylist() {
        if (playlists.list().isNotEmpty()) return
        val url = secureStore.loadLegacyPlaylistUrl() ?: return
        val entry = playlists.add(str(R.string.my_playlist), if (xtreamLogin(url) != null) PlaylistKind.XTREAM else PlaylistKind.URL)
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

    val logoCache by lazy { LogoCache(File(cacheDir, "logos").path) }

    val homeAssistant by lazy { HomeAssistant(this, secureStore) }

    val updater by lazy { AppUpdater(this) }

    fun setTheme(variant: ThemeVariant) {
        AppColors.variant = variant
        getSharedPreferences("ui", MODE_PRIVATE).edit().putString("theme", variant.id).apply()
    }

    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
        Lang.init(this)
        AppColors.variant = ThemeVariant.fromId(getSharedPreferences("ui", MODE_PRIVATE).getString("theme", null))

        Thread({ Lang.applyCore() }, "core-start").start()
    }

    @Volatile var visible = false

    private val homeAssistantStarted = AtomicBoolean(false)

    fun startHomeAssistant() {
        if (homeAssistantStarted.compareAndSet(false, true)) Thread({ Lang.applyCore(); homeAssistant.restart() }, "ha-start").start()
    }
}
