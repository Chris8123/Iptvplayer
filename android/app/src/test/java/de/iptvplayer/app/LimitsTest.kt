package de.iptvplayer.app

import de.iptvplayer.app.media.copyLength
import org.junit.Assert.assertEquals
import org.junit.Test

class LimitsTest {
    @Test
    fun largeFilesNeverYieldNegativeLength() {
        for (remaining in listOf(1L, 8_192L, 2_200_000_000L, 3_000_000_000L, 4_294_967_295L, 4_294_967_296L, 5_000_000_000L, Long.MAX_VALUE)) {
            assertEquals(minOf(remaining, 8_192L).toInt(), copyLength(8_192, 524_288, remaining))
        }
        assertEquals(100, copyLength(8_192, 100, 3_000_000_000L))
    }

    @Test
    fun alarmIsBeforeStartAndNeverInThePast() {
        assertEquals((10_000L - 180) * 1000, alarmTime(10_000, 0))
        assertEquals(10_001_000L, alarmTime(10_000, 10_000_000))
    }
}
