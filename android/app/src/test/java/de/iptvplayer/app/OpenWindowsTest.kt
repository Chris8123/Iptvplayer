package de.iptvplayer.app

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenWindowsTest {
    @Test
    fun restartKeepsTheAppVisible() {
        val windows = OpenWindows()
        windows.opened()
        windows.opened()
        windows.closed()
        assertTrue(windows.any)
        windows.closed()
        assertFalse(windows.any)
    }

    @Test
    fun leavingAndReturningIsNoticed() {
        val windows = OpenWindows()
        assertFalse(windows.any)
        repeat(3) {
            windows.opened()
            assertTrue(windows.any)
            windows.closed()
            assertFalse(windows.any)
        }
    }
}
