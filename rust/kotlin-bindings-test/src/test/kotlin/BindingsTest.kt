import de.iptvplayer.core.CoreException
import de.iptvplayer.core.GroupVisibility
import de.iptvplayer.core.LogoCache
import de.iptvplayer.core.PlaylistStore
import de.iptvplayer.core.ChannelPrefs
import de.iptvplayer.core.displayName
import de.iptvplayer.core.vodDisplayName
import de.iptvplayer.core.epgPresets
import de.iptvplayer.core.PlayerSettings
import de.iptvplayer.core.clampAudioDelay
import de.iptvplayer.core.locateChannelNumber
import de.iptvplayer.core.prepareStream
import de.iptvplayer.core.streamRedirectAllowed
import de.iptvplayer.core.streamUrlAllowed
import de.iptvplayer.core.checkPlaylistUrl
import de.iptvplayer.core.loadPlaylist
import de.iptvplayer.core.parsePlaylist
import de.iptvplayer.core.redactUrl
import de.iptvplayer.core.VodItem
import de.iptvplayer.core.VodKind
import de.iptvplayer.core.VodSort
import de.iptvplayer.core.vodMovieDetails
import de.iptvplayer.core.HaClient
import de.iptvplayer.core.HaCommand
import de.iptvplayer.core.HaConfig
import de.iptvplayer.core.HaListener
import de.iptvplayer.core.HaState
import de.iptvplayer.core.HaTls
import de.iptvplayer.core.Reminder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BindingsTest {
    @Test
    fun parsesPlaylistAcrossFfi() {
        val m3u = """
            #EXTM3U url-tvg="http://epg.example/e.xml"
            #EXTINF:-1 tvg-id="ard" tvg-logo="https://l.example/ard.png" group-title="Deutschland",Das Erste
            http://p.example/1.ts
            #EXTINF:-1 group-title="Sport",Sport 1
            file:///etc/passwd
        """.trimIndent()
        val pl = parsePlaylist(m3u.toByteArray())
        assertEquals(1, pl.channels.size)
        assertEquals("Das Erste", pl.channels[0].name)
        assertEquals("https://l.example/ard.png", pl.channels[0].logo)
        assertEquals(1u, pl.skippedEntries)
        assertEquals(listOf("http://epg.example/e.xml"), pl.epgUrls)
    }

    @Test
    fun errorsCarryGermanMessages() {
        val e = assertFailsWith<CoreException.NotAPlaylist> { parsePlaylist("<html>".toByteArray()) }
        assertEquals("Die Daten sind keine M3U-Playlist", e.message)
        assertFailsWith<CoreException.InvalidUrl> { loadPlaylist("file:///sdcard/x.m3u") }
    }

    @Test
    fun urlCheckAndRedaction() {
        assertTrue(checkPlaylistUrl("http://a.example/get.php").insecure)
        assertFalse(checkPlaylistUrl("https://a.example/get.php").insecure)
        assertFalse(checkPlaylistUrl("content://x").valid)
        val r = redactUrl("http://h.example/get.php?username=chris&password=geheim")
        assertFalse("geheim" in r || "chris" in r)
    }

    @Test
    fun groupVisibilityPersists() {
        val f = File(Files.createTempDirectory("vis").toFile(), "hidden.txt").path
        GroupVisibility(f).use { it.setHidden("Sport", true); it.setHidden(null, true) }
        GroupVisibility(f).use {
            assertTrue(it.isHidden("Sport"))
            assertTrue(it.isHidden(null))
            assertEquals(setOf("", "Sport"), it.hiddenGroups().toSet())
        }
    }

    @Test
    fun logoCacheRejectsLocalTargets() {
        LogoCache(Files.createTempDirectory("logos").toString()).use {
            assertNull(it.load("http://127.0.0.1:1/x.png"))
            assertNull(it.load("file:///etc/passwd"))
        }
    }

    @Test
    fun playlistStoreAcrossFfi() {
        val dir = Files.createTempDirectory("db").toFile()
        val m3u = File(dir, "x.m3u")
        PlaylistStore(File(dir, "pl.db").path).use { store ->
            assertNull(store.summary())
            assertFailsWith<CoreException.InvalidUrl> { store.importPlaylist("file://" + m3u.path) }
            assertTrue(store.groups().isEmpty())
            assertTrue(store.channels(null, 0u, 10u).isEmpty())
        }
        assertEquals(
            "http://h.example/live/u/p/1.ts",
            prepareStream("http://h.example/live/{U}/{P}/1.ts", "http://h.example/get.php?username=u&password=p", null, null).url,
        )
    }

    @Test
    fun epgAndDisplayNamesAcrossFfi() {
        val dn = displayName("DE - SKY NATURE 4K")
        assertEquals("Sky Nature", dn.name); assertEquals("DE", dn.country); assertEquals(listOf("4K"), dn.tags)
        val v = vodDisplayName("DE-[4K] - Star Trek (2022) (US)")
        assertEquals("Star Trek", v.name); assertEquals("DE", v.country); assertEquals(listOf("4K"), v.tags)
        val dir = Files.createTempDirectory("epg").toFile()
        PlaylistStore(File(dir, "pl.db").path).use { store ->
            assertNull(store.epgSummary())
            val nn = store.nowNext(listOf("A.de"), 0L)
            assertEquals("A.de", nn[0].tvgId); assertNull(nn[0].current)
            assertTrue(store.programmes("a.de", 0L, Long.MAX_VALUE).isEmpty())
            assertFailsWith<CoreException.Epg> { store.importEpg("http://h.example/list.m3u", emptyList()) }
            assertNull(store.epgSourceUrl())
            assertFailsWith<CoreException> { store.setEpgSourceUrl("file:///etc/passwd") }
            store.setEpgSourceUrl(epgPresets().first().url)
            assertTrue(store.epgSourceUrl()!!.startsWith("https://"))
            store.setEpgSourceUrl(null)
            assertNull(store.epgSourceUrl())
        }
        assertEquals(2, epgPresets().size)
    }

    @Test
    fun playerFunctionsAcrossFfi() {
        assertFailsWith<CoreException.BlockedHost> { prepareStream("http://127.0.0.1/x.ts", "", null, null) }
        assertFailsWith<CoreException.InvalidUrl> { prepareStream("file:///etc/hosts", "", null, null) }
        assertTrue(prepareStream("https://a.example/i.m3u8", "", "UA", null).isHls)
        assertFalse(streamRedirectAllowed("https://a.example/", "http://b.example/"))
        assertFalse(streamUrlAllowed("http://localhost/"))
        assertEquals(-5000, clampAudioDelay(Int.MIN_VALUE))
        val pos = locateChannelNumber(listOf(2u, 3u), 4u)!!
        assertEquals(1u, pos.groupIndex); assertEquals(1u, pos.index)
        assertNull(locateChannelNumber(listOf(2u), 0u))
        val dir = Files.createTempDirectory("prefs").toFile()
        PlaylistStore(File(dir, "pl.db").path).use { store ->
            store.setChannelPrefs("http://a.example/1.ts", ChannelPrefs(true, 99999, "deu", null))
            assertEquals(ChannelPrefs(true, 5000, "deu", null), store.channelPrefs("http://a.example/1.ts"))
            store.setPlayerSettings(PlayerSettings(true, 9u, 9u, true, true, true))
            val s = store.playerSettings()
            assertEquals(2u.toUByte(), s.bufferProfile); assertEquals(2u.toUByte(), s.aspectMode)
        }
    }

    @Test
    fun bulkGroupVisibility() {
        val f = File(Files.createTempDirectory("vis").toFile(), "hidden.txt").path
        GroupVisibility(f).use { it.setHiddenMany(listOf("DE| A", "UK| B", null), true); it.setHiddenMany(listOf("DE| A"), false) }
        GroupVisibility(f).use { assertEquals(setOf("", "UK| B"), it.hiddenGroups().toSet()) }
    }

    @Test
    fun vodAcrossFfi() {
        val dir = Files.createTempDirectory("vod").toFile()
        PlaylistStore(File(dir, "pl.db").path).use { store ->
            assertNull(store.vodSummary())
            assertFailsWith<CoreException> { store.importVod("http://h.example/list.m3u") }
            assertFailsWith<CoreException> { vodMovieDetails("http://h.example/list.m3u", "1") }
            val item = VodItem(VodKind.MOVIE, "42", "Film\u0000 A", "javascript:alert(1)", 3000u, 99f, null, null, null)
            store.vodSetFavorite(item, true)
            val fav = store.vodFavorites(VodKind.MOVIE).single()
            assertEquals("Film A", fav.name); assertNull(fav.poster); assertNull(fav.year); assertNull(fav.rating)
            assertFailsWith<CoreException> { store.vodSetFavorite(item.copy(id = "../1"), true) }
            store.vodSaveProgress(item, null, 600_000uL, 6_000_000uL)
            assertEquals(600_000uL, store.vodPositions(listOf("m:42", "x' OR 1=1")).single().positionMs)
            assertEquals("42", store.vodContinue(10u).single().item.id)
            assertTrue(store.vodSearch(VodKind.MOVIE, "%_", emptyList(), 10u).isEmpty())
            assertEquals(VodSort.ADDED, store.vodSort(VodKind.SERIES))
            store.setVodSort(VodKind.SERIES, VodSort.YEAR)
            assertEquals(VodSort.YEAR, store.vodSort(VodKind.SERIES))
            assertTrue(store.vodItems(VodKind.MOVIE, null, emptyList(), VodSort.RATING, 0u, 10u).isEmpty())
        }
    }

    @Test
    fun homeAssistantAcrossFfi() {
        val cfg = HaConfig("8.8.8.8", 1883u, "iptv", "geheim", HaTls.Off, "Fire TV", "a1b2c3d4e5f6")
        val got = CountDownLatch(1)
        var msg = ""
        val listener = object : HaListener {
            override fun onCommand(command: HaCommand) {}
            override fun onConnection(connected: Boolean, message: String) { msg = message; got.countDown() }
        }
        assertFailsWith<CoreException> { HaClient(cfg.copy(deviceId = "../x"), listener) }
        assertFailsWith<CoreException> { HaClient(cfg.copy(tls = HaTls.Pinned("zz")), listener) }
        HaClient(cfg, listener).use { c ->
            c.start()
            c.publishState(HaState("playing", "ARD", 1u, null, null, 50u.toUByte()))
            assertTrue(got.await(10, TimeUnit.SECONDS), "Rückruf aus dem Rust-Thread")
            assertTrue(msg.contains("Heimnetz"), msg)
            assertFalse(msg.contains("geheim"))
            c.stop()
        }
        val dir = Files.createTempDirectory("ha").toFile()
        PlaylistStore(File(dir, "pl.db").path).use { store ->
            val start = System.currentTimeMillis() / 1000 + 3600
            assertTrue(store.addReminder(Reminder("http://h/live/{U}/{P}/1.ts", "ARD", "Tatort", start, start + 5400)))
            assertEquals("Tatort", store.reminders().single().title)
            assertTrue(store.takeDueReminders(start - 60, 120u).single().title == "Tatort")
            assertTrue(store.reminders().isEmpty())
        }
    }
}
