package de.iptvplayer.app

import de.iptvplayer.app.ha.HaCountdown
import de.iptvplayer.app.ui.formatCountdown
import org.junit.Assert.assertEquals
import org.junit.Test

class CountdownTest {
    @Test
    fun remainingStaysInRange() {
        val c = HaCountdown(120, 200_000L)
        assertEquals(120, c.remaining(80_000L))
        assertEquals(120, c.remaining(0L))
        assertEquals(1, c.remaining(199_999L))
        assertEquals(0, c.remaining(200_000L))
        assertEquals(0, c.remaining(900_000L))
    }

    @Test
    fun formatsTime() {
        assertEquals("2:00", formatCountdown(120))
        assertEquals("0:09", formatCountdown(9))
        assertEquals("1:00:05", formatCountdown(3605))
    }
}
