package de.iptvplayer.app.ui

import android.util.LruCache
import de.iptvplayer.core.DisplayName
import de.iptvplayer.core.displayName
import de.iptvplayer.core.vodDisplayName

private val liveNames = LruCache<String, DisplayName>(4096)
private val vodNames = LruCache<String, DisplayName>(2048)

fun cachedDisplayName(raw: String): DisplayName =
    liveNames.get(raw) ?: displayName(raw).also { liveNames.put(raw, it) }

fun cachedVodDisplayName(raw: String): DisplayName =
    vodNames.get(raw) ?: vodDisplayName(raw).also { vodNames.put(raw, it) }

val DisplayName.full: String get() = playlist?.let { "$it › $name" } ?: name
