package de.iptvplayer.app.data

import android.content.Context
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.Lang
import de.iptvplayer.app.LangChoice
import de.iptvplayer.app.ha.HaSettings
import de.iptvplayer.app.ha.HaTlsMode
import de.iptvplayer.app.ui.ThemeVariant
import de.iptvplayer.core.pinExport
import de.iptvplayer.core.pinInit
import de.iptvplayer.core.pinRestore
import de.iptvplayer.core.BackupDocument
import de.iptvplayer.core.BackupHa
import de.iptvplayer.core.BackupPlaylist
import de.iptvplayer.core.GroupVisibility
import de.iptvplayer.core.PlaylistKind
import de.iptvplayer.core.PlaylistStore
import de.iptvplayer.core.SmbTarget
import org.json.JSONObject
import java.io.File

class BackupManager(private val app: IptvApp) {
    class Collected(val document: BackupDocument, val skippedFilePlaylists: Int)

    fun smbTarget(): SmbTarget? {
        val json = app.secureStore.loadSmbTarget() ?: return null
        return runCatching {
            val o = JSONObject(json)
            SmbTarget(
                host = o.getString("host"),
                port = o.optInt("port", 0).coerceIn(0, 65535).toUShort(),
                share = o.getString("share"),
                folder = o.optString("folder"),
                username = o.getString("username"),
                password = o.getString("password"),
                domain = o.optString("domain"),
            )
        }.getOrNull()
    }

    fun saveSmbTarget(t: SmbTarget?) {
        if (t == null) return app.secureStore.saveSmbTarget(null)
        val o = JSONObject()
            .put("host", t.host.trim()).put("port", t.port.toInt()).put("share", t.share.trim()).put("folder", t.folder.trim())
            .put("username", t.username.trim()).put("password", t.password).put("domain", t.domain.trim())
        app.secureStore.saveSmbTarget(o.toString())
    }

    fun collect(): Collected {
        val reg = app.playlists
        val entries = reg.list()
        val usable = entries.filter { it.kind != PlaylistKind.FILE }
        val activeId = reg.active()?.id
        val playlists = usable.mapNotNull { e ->
            val source = app.secureStore.loadPlaylistSource(e.id) ?: return@mapNotNull null
            val data = if (activeId == e.id) app.playlistStore.exportUserData()
            else PlaylistStore(File(app.dataDir(e.id), "playlist.db").path).use { it.exportUserData() }
            val dir = app.prefsDir(e.id)
            BackupPlaylist(
                id = e.id,
                name = e.name,
                kind = e.kind,
                source = source,
                hiddenGroups = GroupVisibility(File(dir, "hidden_groups.txt").path).hiddenGroups(),
                hiddenMovies = GroupVisibility(File(dir, "hidden_movie_categories.txt").path).hiddenGroups(),
                hiddenSeries = GroupVisibility(File(dir, "hidden_series_categories.txt").path).hiddenGroups(),
                data = data,
            )
        }
        val ui = app.getSharedPreferences("ui", Context.MODE_PRIVATE)
        val ha = app.homeAssistant
        val s = ha.settings()
        val doc = BackupDocument(
            createdUnix = (System.currentTimeMillis() / 1000).toULong(),
            appVersion = app.updater.currentVersion,
            active = activeId?.takeIf { id -> playlists.any { it.id == id } },
            theme = ui.getString("theme", null),
            language = ui.getString("lang", null),
            ha = BackupHa(
                enabled = s.enabled,
                host = s.host,
                port = s.port.coerceIn(0, 65535).toUShort(),
                username = s.username,
                tls = s.tls.name,
                pin = s.pin,
                deviceName = s.deviceName,
                password = app.secureStore.loadHaPassword(),
            ),
            pin = pinExport(),
            playlists = playlists,
        )
        return Collected(doc, entries.size - usable.size)
    }

    fun restore(doc: BackupDocument) {
        val reg = app.playlists
        val oldIds = reg.list().map { it.id }
        val tooMany = oldIds.size + doc.playlists.size > MAX_PLAYLISTS
        if (tooMany) oldIds.forEach(app::deletePlaylist)
        pinInit(File(app.noBackupFilesDir, "pin.json").path)
        pinRestore(doc.pin)
        val created = mutableListOf<UInt>()
        val idMap = HashMap<UInt, UInt>()
        try {
            for (p in doc.playlists) {
                val entry = reg.add(p.name, p.kind)
                created += entry.id
                idMap[p.id] = entry.id
                app.secureStore.savePlaylistSource(entry.id, p.source)
                val dir = app.prefsDir(entry.id)
                GroupVisibility(File(dir, "hidden_groups.txt").path).setHiddenMany(p.hiddenGroups, true)
                GroupVisibility(File(dir, "hidden_movie_categories.txt").path).setHiddenMany(p.hiddenMovies, true)
                GroupVisibility(File(dir, "hidden_series_categories.txt").path).setHiddenMany(p.hiddenSeries, true)
                PlaylistStore(File(app.dataDir(entry.id), "playlist.db").path).use { it.importUserData(p.data) }
            }
        } catch (e: Exception) {
            created.forEach { runCatching { app.deletePlaylist(it) } }
            throw e
        }
        if (!tooMany) oldIds.forEach(app::deletePlaylist)
        app.activate(doc.active?.let { idMap[it] } ?: created.firstOrNull())

        doc.theme?.let { app.setTheme(ThemeVariant.fromId(it)) }
        doc.language?.let { Lang.set(LangChoice.fromId(it)) }
        doc.ha?.let { h ->
            val tls = runCatching { HaTlsMode.valueOf(h.tls) }.getOrDefault(HaTlsMode.OFF)
            app.homeAssistant.save(
                HaSettings(h.enabled, h.host, h.port.toInt(), h.username, tls, h.pin, h.deviceName),
                h.password ?: "",
            )
        }
    }

    private companion object {
        const val MAX_PLAYLISTS = 20
    }
}
