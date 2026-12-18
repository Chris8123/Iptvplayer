package de.iptvplayer.app.player

import androidx.media3.ui.AspectRatioFrameLayout

object AspectMode {
    const val COUNT = 5

    fun clamp(mode: Int) = mode.coerceIn(0, COUNT - 1)

    fun next(mode: Int) = (clamp(mode) + 1) % COUNT

    fun resizeMode(mode: Int) = when (clamp(mode)) {
        1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        2, 3, 4 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    }

    fun forcedRatio(mode: Int): Float? = when (clamp(mode)) {
        3 -> 16f / 9f
        4 -> 4f / 3f
        else -> null
    }
}
