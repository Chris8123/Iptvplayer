package de.iptvplayer.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashLogTest {
    @Test
    fun addressesAndCredentialsAreRemoved() {
        val text = "IOException: http://example.org:8080/live/max/geheim/12.ts failed\nat x\nusername=max&password=geheim smb://max:geheim@nas/film rtsp://a/geheim"
        val out = CrashLog.redact(text)
        assertFalse(out, out.contains("geheim"))
        assertFalse(out, out.contains("example.org"))
        assertFalse(out, out.contains("max"))
        assertTrue(out, out.contains("at x"))
    }

    @Test
    fun logStaysSmallAndNewestIsFirst() {
        var log = ""
        repeat(50) { log = CrashLog.prepend("Fehler $it " + "x".repeat(5_000), log) }
        assertTrue(log.length <= 48_000)
        assertEquals(0, log.indexOf("Fehler 49"))
    }
}
