package de.iptvplayer.app

class OpenWindows {
    @Volatile private var count = 0

    val any: Boolean get() = count > 0

    fun opened() { count++ }

    fun closed() { count = (count - 1).coerceAtLeast(0) }
}
