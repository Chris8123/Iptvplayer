package de.iptvplayer.app.ui

import android.os.SystemClock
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
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

private const val RETRY_AFTER_MS = 3 * 60_000L

private object LogoMemory {
    class Entry(val image: ImageBitmap, val px: Int)

    val bitmaps = object : LruCache<String, Entry>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Entry) = value.image.width * value.image.height * 4
    }

    private val failed = LruCache<String, Long>(2000)

    fun failedRecently(url: String): Boolean = failed.get(url)?.let { SystemClock.elapsedRealtime() - it < RETRY_AFTER_MS } == true

    fun markFailed(url: String) {
        failed.put(url, SystemClock.elapsedRealtime())
    }

    val io = java.util.concurrent.Executors.newFixedThreadPool(3) { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "logo-io").apply { isDaemon = true }
    }.asCoroutineDispatcher()
}

@Composable
fun ChannelLogo(url: String?, name: String, size: Dp, modifier: Modifier = Modifier) {
    val bitmap = rememberCachedImage(url, size)
    val shape = RoundedCornerShape(6)
    val m = modifier.size(size).clip(shape)
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, modifier = m, contentScale = ContentScale.Fit)
    } else {
        Box(m.background(MaterialTheme.colorScheme.surfaceVariant), contentAlignment = Alignment.Center) {
            Text(name.take(1).uppercase(), style = MaterialTheme.typography.titleMedium)
        }
    }
}

@Composable
private fun rememberCachedImage(url: String?, size: Dp): ImageBitmap? {
    val app = LocalContext.current.applicationContext as IptvApp
    val px = with(LocalDensity.current) { size.roundToPx() }
    val bitmap by key(url) { produceState(url?.let { LogoMemory.bitmaps.get(it)?.image }, url, px) {
        if (url == null || (LogoMemory.bitmaps.get(url)?.px ?: 0) >= px || LogoMemory.failedRecently(url)) return@produceState
        val bmp = withContext(LogoMemory.io) { app.logoCache.load(url)?.let { decodeScaled(it, px) } }
        if (bmp != null) LogoMemory.bitmaps.put(url, LogoMemory.Entry(bmp, px)) else LogoMemory.markFailed(url)
        if (bmp != null) value = bmp
    } }
    return bitmap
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

@Composable
fun PosterImage(url: String?, name: String, width: Dp, modifier: Modifier = Modifier) {
    val bitmap = rememberCachedImage(url, width)
    val m = modifier.width(width).aspectRatio(2f / 3f).clip(themeShape(8))
    if (bitmap != null) {
        Image(bitmap, contentDescription = null, modifier = m, contentScale = ContentScale.Crop)
    } else {
        Box(m.background(AppColors.surfaceHigh).padding(8.dp), contentAlignment = Alignment.Center) {
            Text(name, style = MaterialTheme.typography.labelMedium, color = AppColors.textDim, maxLines = 4)
        }
    }
}

@Composable
fun ThumbImage(url: String, width: Dp, modifier: Modifier = Modifier) {
    val bitmap = rememberCachedImage(url, width)
    val m = modifier.width(width).aspectRatio(16f / 9f).clip(themeShape(6)).background(AppColors.surfaceHigh)
    if (bitmap != null) Image(bitmap, contentDescription = null, modifier = m, contentScale = ContentScale.Crop) else Box(m)
}
