package de.iptvplayer.app.ui

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import de.iptvplayer.app.IptvApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private object LogoMemory {
    // Nach Bytes begrenzt (Poster sind viel größer als Logos): höchstens 48 MB Bilder im RAM.
    val bitmaps = object : LruCache<String, ImageBitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    // URLs ohne gültiges Bild nicht bei jedem Scrollen neu anfragen.
    val failed = LruCache<String, Boolean>(2000)
    // Begrenzte Parallelität: Logos sollen den Playlist-Download nicht ausbremsen.
    val io = Dispatchers.IO.limitedParallelism(6)
}

/**
 * Zeigt das Senderlogo aus `tvg-logo`. Laden/Prüfen/Cachen übernimmt der
 * Rust-Kern; hier wird nur auf Zielgröße heruntergerechnet dekodiert.
 */
@Composable
fun ChannelLogo(url: String?, name: String, size: Dp, modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext as IptvApp
    val px = with(LocalDensity.current) { size.roundToPx() }
    // key(url): eigener Zustand je URL. Ohne key behielt produceState beim Wechsel den alten
    // Wert (Bug: Romance TV zeigte das RTL-Logo des vorherigen Senders).
    val bitmap by key(url) { produceState(url?.let { LogoMemory.bitmaps.get(it) }, url) {
        if (url == null || value != null || LogoMemory.failed.get(url) == true) return@produceState
        val bmp = withContext(LogoMemory.io) { app.logoCache.load(url)?.let { decodeScaled(it, px) } }
        if (bmp != null) LogoMemory.bitmaps.put(url, bmp) else LogoMemory.failed.put(url, true)
        value = bmp
    } }
    val shape = RoundedCornerShape(6)
    val m = modifier.size(size).clip(shape)
    val current = bitmap
    if (current != null) {
        Image(current, contentDescription = null, modifier = m, contentScale = ContentScale.Fit)
    } else {
        // Platzhalter: Anfangsbuchstabe des Senders
        Box(m.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Text(name.take(1).uppercase(), style = MaterialTheme.typography.titleMedium)
        }
    }
}

private fun decodeScaled(data: ByteArray, targetPx: Int): ImageBitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(data, 0, data.size, opts)?.asImageBitmap()
}

/** Film-/Serienposter (Hochformat 2:3), gleicher Cache wie die Senderlogos. */
@Composable
fun PosterImage(url: String?, name: String, width: Dp, modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext as IptvApp
    val px = with(LocalDensity.current) { width.roundToPx() }
    // key(url): eigener Zustand je URL. Ohne key behielt produceState beim Wechsel den alten
    // Wert (Bug: Romance TV zeigte das RTL-Logo des vorherigen Senders).
    val bitmap by key(url) { produceState(url?.let { LogoMemory.bitmaps.get(it) }, url) {
        if (url == null || value != null || LogoMemory.failed.get(url) == true) return@produceState
        val bmp = withContext(LogoMemory.io) { app.logoCache.load(url)?.let { decodeScaled(it, px) } }
        if (bmp != null) LogoMemory.bitmaps.put(url, bmp) else LogoMemory.failed.put(url, true)
        value = bmp
    } }
    val m = modifier.width(width).aspectRatio(2f / 3f).clip(RoundedCornerShape(8.dp))
    val current = bitmap
    if (current != null) {
        Image(current, contentDescription = null, modifier = m, contentScale = ContentScale.Crop)
    } else {
        Box(m.background(AppColors.surfaceHigh).padding(8.dp), contentAlignment = Alignment.Center) {
            Text(name, style = MaterialTheme.typography.labelMedium, color = AppColors.textDim, maxLines = 4)
        }
    }
}

/** Vorschaubild einer Folge (16:9), gleicher Cache; ohne Bild bleibt die Fläche leer. */
@Composable
fun ThumbImage(url: String, width: Dp, modifier: Modifier = Modifier) {
    val app = LocalContext.current.applicationContext as IptvApp
    val px = with(LocalDensity.current) { width.roundToPx() }
    val bitmap by key(url) { produceState(LogoMemory.bitmaps.get(url), url) {
        if (value != null || LogoMemory.failed.get(url) == true) return@produceState
        val bmp = withContext(LogoMemory.io) { app.logoCache.load(url)?.let { decodeScaled(it, px) } }
        if (bmp != null) LogoMemory.bitmaps.put(url, bmp) else LogoMemory.failed.put(url, true)
        value = bmp
    } }
    val m = modifier.width(width).aspectRatio(16f / 9f).clip(RoundedCornerShape(6.dp)).background(AppColors.surfaceHigh)
    val current = bitmap
    if (current != null) Image(current, contentDescription = null, modifier = m, contentScale = ContentScale.Crop) else Box(m)
}
