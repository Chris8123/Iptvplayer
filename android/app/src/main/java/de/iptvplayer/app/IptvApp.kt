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
import de.iptvplayer.core.LibraryMember
import de.iptvplayer.core.LibraryVisibility
import de.iptvplayer.core.LogoCache
import de.iptvplayer.core.PlaylistEntry
import de.iptvplayer.core.PlaylistKind
import de.iptvplayer.core.PlaylistLibrary
import de.iptvplayer.core.PlaylistRegistry
import de.iptvplayer.core.PlaylistStore
import de.iptvplayer.core.VisibilityMember
import de.iptvplayer.core.libraryForget
import de.iptvplayer.core.pinInit
import de.iptvplayer.core.xtreamLogin
import java.io.File

class PlaylistSource(
    val id: UInt?, val name: String, val store: PlaylistStore,
    val groups: GroupVisibility, val movies: GroupVisibility, val series: GroupVisibility,
    private val loadUrl: () -> String?,
) {
    @Volatile private var knownUrl: String? = null
    val url: String? get() = knownUrl ?: loadUrl().also { knownUrl = it }
}

class IptvApp : Application() {
    val secureStore by lazy { SecureStore(this) }

    val playlists by lazy { PlaylistRegistry(File(filesDir, "playlists.json").path) }

    private class Session(
        val id: UInt?, val sources: List<PlaylistSource>, val library: PlaylistLibrary,
        val groups: LibraryVisibility, val movies: LibraryVisibility, val series: LibraryVisibility,
    )

    @Volatile private var session: Session? = null

    private fun session(): Session = session ?: synchronized(this) {
        session ?: run {
            migrateSinglePlaylist()
            openSession(playlists.active()?.id)
        }.also { session = it }
    }

    private fun openSession(id: UInt?): Session {
        pinInit(File(noBackupFilesDir, "pin.json").path)
        val entries = playlists.list()
        val main = openSource(id, entries.firstOrNull { it.id == id }?.name.orEmpty())
        val all = showAll && entries.size > 1
        val sources = if (!all) listOf(main) else entries.mapNotNull { e ->
            if (e.id == id) main else runCatching { openSource(e.id, e.name) }.getOrNull()
        }
        val primary = id ?: 0u
        fun visibility(of: (PlaylistSource) -> GroupVisibility) =
            LibraryVisibility(sources.map { VisibilityMember(it.id ?: 0u, it.name, of(it)) }, primary, all)
        return Session(
            id, sources,
            PlaylistLibrary(sources.map { LibraryMember(it.id ?: 0u, it.name, it.store) }, primary, all, combinedState.path),
            visibility { it.groups }, visibility { it.movies }, visibility { it.series },
        )
    }

    private fun openSource(id: UInt?, name: String): PlaylistSource {
        val prefs = prefsDir(id)
        return PlaylistSource(
            id, name,
            PlaylistStore(File(dataDir(id), "playlist.db").path),
            GroupVisibility(File(prefs, "hidden_groups.txt").path),
            GroupVisibility(File(prefs, "hidden_movie_categories.txt").path),
            GroupVisibility(File(prefs, "hidden_series_categories.txt").path),
        ) { id?.let(secureStore::loadPlaylistSource) }
    }

    private val combinedState: File get() = File(noBackupFilesDir, "all_playlists.json")

    val showAll: Boolean get() = getSharedPreferences("ui", MODE_PRIVATE).getBoolean("all_playlists", false)

    var standby: Boolean
        get() = getSharedPreferences("ui", MODE_PRIVATE).getBoolean("standby", false)
        set(on) { getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("standby", on).apply() }

    fun setShowAll(on: Boolean) = synchronized(this) {
        getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("all_playlists", on).commit()
        session = openSession(playlists.active()?.id)
    }

    fun rename(entry: PlaylistEntry, name: String) = synchronized(this) {
        playlists.update(entry.id, name, entry.kind)
        if (sources.size > 1) session = openSession(playlists.active()?.id)
    }

    val sources: List<PlaylistSource> get() = session().sources

    fun originOf(value: String): Pair<String, String?> {
        val s = session()
        val origin = s.library.origin(value)
        return origin.value to s.sources.firstOrNull { (it.id ?: 0u) == origin.playlist }?.url
    }

    fun dataDir(id: UInt?) = File(noBackupFilesDir, "playlists/${id ?: 0u}").apply { mkdirs() }
    fun prefsDir(id: UInt?) = File(filesDir, "playlists/${id ?: 0u}").apply { mkdirs() }

    val playlistStore: PlaylistLibrary get() = session().library

    val groupVisibility: LibraryVisibility get() = session().groups
    val movieVisibility: LibraryVisibility get() = session().movies
    val seriesVisibility: LibraryVisibility get() = session().series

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
        runCatching { libraryForget(combinedState.path, id) }
        if (session?.sources?.any { it.id == id } == true) activate(null)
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

    val windows = OpenWindows()

    val visible: Boolean get() = windows.any

    private val homeAssistantStarted = AtomicBoolean(false)

    fun startHomeAssistant() {
        if (homeAssistantStarted.compareAndSet(false, true)) Thread({ Lang.applyCore(); homeAssistant.restart() }, "ha-start").start()
    }
}
