package de.iptvplayer.app.media

import java.io.ByteArrayInputStream
import android.media.ExifInterface
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import de.iptvplayer.core.MediaKind
import de.iptvplayer.core.mediaDecodeImage
import de.iptvplayer.core.mediaIsRaw
import de.iptvplayer.core.mediaRawPreview
import de.iptvplayer.core.mediaTiffOrientation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

sealed interface Loaded {
    class Still(val bitmap: Bitmap) : Loaded
    class Anim(val drawable: Drawable, val width: Int, val height: Int) : Loaded
}

const val MAX_VIEW_BYTES = 96 * 1024 * 1024
const val MAX_THUMB_IMAGE_BYTES = 24 * 1024 * 1024
const val RAW_HEAD_BYTES = 4 * 1024 * 1024
const val MAX_PIXELS = 150_000_000L

object MediaImages {
    fun decode(bytes: ByteArray, name: String, maxDim: Int): Loaded? {
        var data = bytes
        var orientation = 1
        if (mediaIsRaw(name)) {
            mediaRawPreview(bytes)?.let {
                orientation = mediaTiffOrientation(bytes).toInt()
                data = it
            }
        }
        val loaded = platform(data, maxDim) ?: rust(data, maxDim) ?: return null
        return if (orientation == 1) loaded else rotate(loaded, orientation)
    }

    private fun platform(data: ByteArray, maxDim: Int): Loaded? = runCatching {
        if (Build.VERSION.SDK_INT >= 28) {
            val src = ImageDecoder.createSource(ByteBuffer.wrap(data))
            val d = ImageDecoder.decodeDrawable(src) { decoder, info, _ ->
                if (info.size.width.toLong() * info.size.height > MAX_PIXELS) throw java.io.IOException("too many pixels")
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                var n = 1
                while (maxOf(info.size.width, info.size.height) / n > maxDim) n *= 2
                if (n > 1) decoder.setTargetSampleSize(n)
            }
            when (d) {
                is AnimatedImageDrawable -> Loaded.Anim(d, d.intrinsicWidth, d.intrinsicHeight)
                is BitmapDrawable -> Loaded.Still(d.bitmap)
                else -> null
            }
        } else {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(data, 0, data.size, o)
            if (o.outWidth.toLong() * o.outHeight > MAX_PIXELS) return@runCatching null
            var n = 1
            while (maxOf(o.outWidth, o.outHeight) / n > maxDim) n *= 2
            val b = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = n })
            b?.let { rotate(Loaded.Still(it), exifOrientation(data)) }
        }
    }.getOrNull()

    private fun exifOrientation(data: ByteArray): Int = runCatching {
        ExifInterface(ByteArrayInputStream(data)).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

    private fun rust(data: ByteArray, maxDim: Int): Loaded? = runCatching {
        val d = mediaDecodeImage(data, maxDim.toUInt())
        val bmp = Bitmap.createBitmap(d.width.toInt(), d.height.toInt(), Bitmap.Config.ARGB_8888)
        bmp.copyPixelsFromBuffer(ByteBuffer.wrap(d.rgba))
        Loaded.Still(bmp)
    }.getOrNull()

    private fun rotate(l: Loaded, orientation: Int): Loaded {
        if (l !is Loaded.Still) return l
        val m = Matrix()
        when (orientation) {
            2 -> m.postScale(-1f, 1f)
            3 -> m.postRotate(180f)
            4 -> m.postScale(1f, -1f)
            5 -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            6 -> m.postRotate(90f)
            7 -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            8 -> m.postRotate(270f)
            else -> return l
        }
        return runCatching { Loaded.Still(Bitmap.createBitmap(l.bitmap, 0, 0, l.bitmap.width, l.bitmap.height, m, true)) }.getOrDefault(l)
    }
}

object MediaThumbs {
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 10).toInt().coerceIn(8 shl 20, 48 shl 20)) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val failed = java.util.Collections.synchronizedSet(HashSet<String>())
    private val gate = Semaphore(3)

    fun cached(key: String): Bitmap? = cache.get(key)

    fun key(backend: MediaBackend, node: MediaNode, px: Int) = "${backend.def.id}|${node.locator}|${node.modified}|${node.size}|$px"

    fun clear() {
        cache.evictAll()
        failed.clear()
    }

    suspend fun load(backend: MediaBackend, node: MediaNode, px: Int): Bitmap? {
        val key = key(backend, node, px)
        cache.get(key)?.let { return it }
        if (key in failed) return null
        val bmp = withContext(Dispatchers.IO) { gate.withPermit { cache.get(key) ?: runCatching { make(backend, node, px) }.getOrNull() } }
        if (bmp == null) failed += key else cache.put(key, bmp)
        return bmp
    }

    private fun make(backend: MediaBackend, node: MediaNode, px: Int): Bitmap? = when (node.kind) {
        MediaKind.IMAGE -> {
            val raw = mediaIsRaw(node.name)
            if (!raw && node.size > MAX_THUMB_IMAGE_BYTES) null
            else {
                val bytes = if (raw) backend.readHead(node, RAW_HEAD_BYTES) else backend.readBytes(node, MAX_THUMB_IMAGE_BYTES)
                (MediaImages.decode(bytes, node.name, px) as? Loaded.Still)?.bitmap?.let { fit(it, px) }
            }
        }
        MediaKind.VIDEO -> backend.retriever(node).use { r ->
            val dur = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val frame = r.getFrameAtTime(dur * 100, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: r.getFrameAtTime(0)
            frame?.let { fit(it, px) }
        }
        MediaKind.AUDIO -> backend.retriever(node).use { r ->
            r.embeddedPicture?.let { (MediaImages.decode(it, "x.jpg", px) as? Loaded.Still)?.bitmap?.let { b -> fit(b, px) } }
        }
        else -> null
    }

    private fun fit(b: Bitmap, px: Int): Bitmap {
        val m = maxOf(b.width, b.height)
        if (m <= px) return b
        val s = px.toFloat() / m
        return Bitmap.createScaledBitmap(b, (b.width * s).toInt().coerceAtLeast(1), (b.height * s).toInt().coerceAtLeast(1), true)
    }
}

private inline fun <R> android.media.MediaMetadataRetriever.use(block: (android.media.MediaMetadataRetriever) -> R): R =
    try { block(this) } finally { runCatching { release() } }
