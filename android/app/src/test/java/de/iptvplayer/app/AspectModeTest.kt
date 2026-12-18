package de.iptvplayer.app

import androidx.media3.ui.AspectRatioFrameLayout
import de.iptvplayer.app.player.AspectMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AspectModeTest {
    @Test
    fun cyclingVisitsEveryModeAndWraps() {
        var m = 0
        val seen = mutableListOf<Int>()
        repeat(AspectMode.COUNT) { seen += m; m = AspectMode.next(m) }
        assertEquals(listOf(0, 1, 2, 3, 4), seen)
        assertEquals(0, m)
    }

    @Test
    fun outOfRangeIsClamped() {
        assertEquals(4, AspectMode.clamp(200))
        assertEquals(0, AspectMode.clamp(-1))
    }

    @Test
    fun modesMapToDistinctLayouts() {
        assertEquals(AspectRatioFrameLayout.RESIZE_MODE_FIT, AspectMode.resizeMode(0))
        assertEquals(AspectRatioFrameLayout.RESIZE_MODE_ZOOM, AspectMode.resizeMode(1))
        assertEquals(AspectRatioFrameLayout.RESIZE_MODE_FILL, AspectMode.resizeMode(2))
        assertNull(AspectMode.forcedRatio(0))
        assertNull(AspectMode.forcedRatio(2))
        assertEquals(16f / 9f, AspectMode.forcedRatio(3)!!, 0.001f)
        assertEquals(4f / 3f, AspectMode.forcedRatio(4)!!, 0.001f)
    }
}
