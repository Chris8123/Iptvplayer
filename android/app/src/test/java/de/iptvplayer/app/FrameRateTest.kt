package de.iptvplayer.app.player

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameRateTest {
    private fun times(fps: Double, n: Int = 75) = List(n) { (it * 1_000_000 / fps).toLong() }

    @Test
    fun usualRatesAreRecognised() {
        assertEquals(25f, detectFrameRate(times(25.0)))
        assertEquals(50f, detectFrameRate(times(50.0)))
        assertEquals(30f, detectFrameRate(times(30.0)))
        assertEquals(60f, detectFrameRate(times(60.0)))
    }

    @Test
    fun pauseIsIgnoredOnlyWhileTheDisplaySwitches() {
        assertFalse(DisplaySwitch.settling(1_000))
        DisplaySwitch.started(5_000)
        assertTrue(DisplaySwitch.settling(5_000))
        assertTrue(DisplaySwitch.settling(14_999))
        assertFalse(DisplaySwitch.settling(15_000))
    }

    @Test
    fun nonsenseIsIgnored() {
        assertNull(detectFrameRate(emptyList()))
        assertNull(detectFrameRate(List(75) { 0L }))
        assertNull(detectFrameRate(List(75) { (75 - it) * 40_000L }))
        assertNull(detectFrameRate(times(13.0)))
    }

    @Test
    fun displayFollowsTheContent() {
        val tv = listOf(60f, 59.94f, 50f, 30f, 29.97f, 25f, 24f, 23.976f)
        assertEquals(50f, pickRefreshRate(tv, 60f, 25f))
        assertEquals(50f, pickRefreshRate(tv, 60f, 50f))
        assertEquals(24f, pickRefreshRate(tv, 60f, 24f))
        assertEquals(23.976f, pickRefreshRate(tv, 60f, 23.976f))
        assertEquals(60f, pickRefreshRate(tv, 50f, 30f))
        assertEquals(59.94f, pickRefreshRate(tv, 50f, 29.97f))
        assertEquals(100f, pickRefreshRate(listOf(120f, 100f), 120f, 25f))
    }

    @Test
    fun noSwitchWithoutNeedOrChoice() {
        assertNull(pickRefreshRate(listOf(50f, 60f), 50f, 25f))
        assertNull(pickRefreshRate(listOf(60f), 60f, 25f))
        assertNull(pickRefreshRate(listOf(120f, 60f), 120f, 24f))
    }

    @Test
    fun rangesNeverLeaveTheList() {
        assertEquals(0..5, (0..99).intersectRange(-7, 5))
        assertEquals(95..99, (0..99).intersectRange(95, 120))
        assertEquals(emptyList<Int>(), emptyList<Int>().let { it.slice(it.indices.intersectRange(0, 20)) })
        assertEquals(emptyList<Int>(), listOf(1, 2).let { it.slice(it.indices.intersectRange(IntRange.EMPTY.first, IntRange.EMPTY.last)) })
    }
}
