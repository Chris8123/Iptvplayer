package de.iptvplayer.app.media

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import de.iptvplayer.core.CoreException
import de.iptvplayer.core.MediaEntry
import de.iptvplayer.core.MediaKind
import de.iptvplayer.core.SmbBrowser
import de.iptvplayer.core.SmbHandle
import de.iptvplayer.core.SmbTarget
import de.iptvplayer.core.mediaKindOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

enum class SourceType { SAF, DEVICE, SMB }

class MediaSourceDef(val id: String, val name: String, val type: SourceType, val location: String, val smb: SmbTarget? = null) {
    fun toJson(): JSONObject {
        val o = JSONObject().put("id", id).put("name", name).put("type", type.name).put("location", location)
        smb?.let {
            o.put(
                "smb",
                JSONObject().put("host", it.host).put("port", it.port.toInt()).put("share", it.share).put("folder", it.folder)
                    .put("username", it.username).put("password", it.password).put("domain", it.domain),
            )
        }
        return o
    }

    companion object {
        fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(16)

        fun fromJson(o: JSONObject): MediaSourceDef? = runCatching {
            val id = o.getString("id")
            require(id.isNotEmpty() && id.length <= 64 && id.all { it.isLetterOrDigit() && it.code < 128 })
            val type = SourceType.valueOf(o.getString("type"))
            val smb = o.optJSONObject("smb")?.let {
                SmbTarget(
                    host = it.getString("host"), port = it.optInt("port", 0).coerceIn(0, 65535).toUShort(), share = it.getString("share"),
                    folder = it.optString("folder"), username = it.getString("username"), password = it.getString("password"), domain = it.optString("domain"),
                )
            }
            if (type == SourceType.SMB) requireNotNull(smb)
            MediaSourceDef(id, o.getString("name").take(80), type, o.optString("location"), smb)
        }.getOrNull()

        fun parseList(json: String?): List<MediaSourceDef> {
            if (json.isNullOrEmpty()) return emptyList()
            return runCatching {
                val a = JSONArray(json)
                (0 until minOf(a.length(), MAX_SOURCES)).mapNotNull { fromJson(a.getJSONObject(it)) }
            }.getOrDefault(emptyList())
        }

        fun toJson(list: List<MediaSourceDef>): String = JSONArray().also { a -> list.forEach { a.put(it.toJson()) } }.toString()

        const val MAX_SOURCES = 30
    }
}

class MediaNode(
    val name: String,
    val kind: MediaKind,
    val size: Long,
    val modified: Long,
    val locator: String,
)

fun kindFor(name: String, mime: String?): MediaKind {
    val k = mediaKindOf(name)
    if (k != MediaKind.OTHER || mime == null) return k
    return when {
        mime.startsWith("video/") -> MediaKind.VIDEO
        mime.startsWith("audio/") -> MediaKind.AUDIO
        mime.startsWith("image/") -> MediaKind.IMAGE
        else -> MediaKind.OTHER
    }
}

fun MediaEntry.toNode(parent: String): MediaNode =
    MediaNode(name, kind, size.toLong().coerceAtLeast(0), modified.toLong().coerceAtLeast(0) * 1000, if (parent.isEmpty()) name else "$parent/$name")

interface MediaBackend {
    val def: MediaSourceDef
    fun rootLocator(): String
    fun list(locator: String): List<MediaNode>
    fun uri(node: MediaNode): Uri
    fun readBytes(node: MediaNode, maxBytes: Int): ByteArray
    fun readHead(node: MediaNode, maxBytes: Int): ByteArray
    fun retriever(node: MediaNode): android.media.MediaMetadataRetriever
    fun release() {}
}

const val MAX_LISTED = 20_000

class SafBackend(private val context: Context, override val def: MediaSourceDef) : MediaBackend {
    private val tree: Uri = Uri.parse(def.location)

    override fun rootLocator(): String = DocumentsContract.getTreeDocumentId(tree)

    override fun list(locator: String): List<MediaNode> {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, locator)
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val out = ArrayList<MediaNode>()
        val c = context.contentResolver.query(children, cols, null, null, null) ?: throw IOException()
        c.use {
            while (it.moveToNext() && out.size < MAX_LISTED) {
                val id = it.getString(0) ?: continue
                val name = it.getString(1) ?: continue
                if (name.startsWith(".") || name.any(Char::isISOControl)) continue
                val mime = it.getString(2)
                val size = if (it.isNull(3)) 0 else it.getLong(3)
                val mod = if (it.isNull(4)) 0 else it.getLong(4)
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    out += MediaNode(name, MediaKind.FOLDER, 0, mod, id)
                } else {
                    val kind = kindFor(name, mime)
                    if (kind != MediaKind.OTHER) out += MediaNode(name, kind, size, mod, id)
                }
            }
        }
        return out
    }

    override fun uri(node: MediaNode): Uri = DocumentsContract.buildDocumentUriUsingTree(tree, node.locator)

    override fun readHead(node: MediaNode, maxBytes: Int): ByteArray {
        val s = context.contentResolver.openInputStream(uri(node)) ?: throw IOException()
        return s.use { readUpTo(it, maxBytes) }
    }

    override fun retriever(node: MediaNode) = android.media.MediaMetadataRetriever().also { it.setDataSource(context, uri(node)) }

    override fun readBytes(node: MediaNode, maxBytes: Int): ByteArray {
        val s = context.contentResolver.openInputStream(uri(node)) ?: throw IOException()
        return s.use { readLimited(it, maxBytes) }
    }
}

fun readUpTo(s: java.io.InputStream, max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (out.size() < max) {
        val n = s.read(buf, 0, minOf(buf.size, max - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

fun readLimited(s: java.io.InputStream, max: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(64 * 1024)
    while (true) {
        val n = s.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        if (out.size() > max) throw IOException("too large")
    }
    return out.toByteArray()
}

fun isInside(root: File, f: File): Boolean {
    val r = root.canonicalFile.path
    val c = f.canonicalFile.path
    return c == r || c.startsWith(r + File.separator)
}

fun safeLabel(name: String): String =
    name.filter { c -> !c.isISOControl() && Character.getType(c) != Character.FORMAT.toInt() && c != '\u2028' && c != '\u2029' }.take(255)

class DeviceBackend(override val def: MediaSourceDef) : MediaBackend {
    private val root: File = File(def.location).canonicalFile

    private fun inside(f: File): File {
        if (!isInside(root, f)) throw IOException("outside")
        return f.canonicalFile
    }

    override fun rootLocator(): String = root.path

    override fun list(locator: String): List<MediaNode> {
        val dir = inside(File(locator))
        val files = dir.listFiles() ?: throw IOException()
        val out = ArrayList<MediaNode>()
        for (f in files) {
            if (out.size >= MAX_LISTED) break
            val name = f.name
            if (name.startsWith(".") || name.any(Char::isISOControl)) continue
            if (f.isDirectory) out += MediaNode(name, MediaKind.FOLDER, 0, f.lastModified(), f.path)
            else {
                val kind = mediaKindOf(name)
                if (kind != MediaKind.OTHER) out += MediaNode(name, kind, f.length(), f.lastModified(), f.path)
            }
        }
        return out
    }

    override fun uri(node: MediaNode): Uri = Uri.fromFile(inside(File(node.locator)))

    override fun readHead(node: MediaNode, maxBytes: Int): ByteArray = inside(File(node.locator)).inputStream().use { readUpTo(it, maxBytes) }

    override fun retriever(node: MediaNode) = android.media.MediaMetadataRetriever().also { it.setDataSource(inside(File(node.locator)).path) }

    override fun readBytes(node: MediaNode, maxBytes: Int): ByteArray = inside(File(node.locator)).inputStream().use { readLimited(it, maxBytes) }

    companion object {
        fun roots(context: Context): List<File> {
            val out = LinkedHashSet<File>()
            context.getExternalFilesDirs(null).filterNotNull().forEach { d ->
                val p = d.path
                val i = p.indexOf("/Android/")
                if (i > 0) out += File(p.substring(0, i))
            }
            if (Build.VERSION.SDK_INT >= 30) {
                val sm = context.getSystemService(StorageManager::class.java)
                sm.storageVolumes.forEach { v -> v.directory?.let { out += it } }
            }
            return out.filter { it.isDirectory && it.canRead() }
        }
    }
}

class SmbBackend(override val def: MediaSourceDef) : MediaBackend {
    private val target: SmbTarget = requireNotNull(def.smb)
    private var browser: SmbBrowser? = null

    @Synchronized
    fun browser(): SmbBrowser = browser ?: SmbBrowser.connect(target).also { browser = it }

    @Synchronized
    private fun reset() {
        browser?.destroy()
        browser = null
    }

    fun newStreamBrowser(): SmbBrowser = SmbBrowser.connect(target)

    private var thumbs: SmbBrowser? = null

    @Synchronized
    fun thumbBrowser(): SmbBrowser = thumbs ?: SmbBrowser.connect(target).also { thumbs = it }

    @Synchronized
    private fun resetThumbs() {
        thumbs?.destroy()
        thumbs = null
    }

    override fun readHead(node: MediaNode, maxBytes: Int): ByteArray = try {
        val b = thumbBrowser()
        val h = b.open(node.locator)
        try {
            val out = java.io.ByteArrayOutputStream()
            val limit = minOf(h.size.toLong(), maxBytes.toLong())
            while (out.size() < limit) {
                val d = b.read(h.id, out.size().toULong(), minOf(1024 * 1024L, limit - out.size()).toUInt())
                if (d.isEmpty()) break
                out.write(d)
            }
            out.toByteArray()
        } finally {
            runCatching { b.close(h.id) }
        }
    } catch (e: CoreException) {
        resetThumbs()
        throw e
    }

    override fun retriever(node: MediaNode) = android.media.MediaMetadataRetriever().also {
        it.setDataSource(SmbMediaDataSource(thumbBrowser(), node.locator))
    }

    override fun rootLocator(): String = ""

    override fun list(locator: String): List<MediaNode> {
        val entries = try {
            browser().list(locator)
        } catch (e: CoreException) {
            reset()
            throw e
        }
        return entries.map { it.toNode(locator) }
    }

    override fun uri(node: MediaNode): Uri = smbUri(def.id, node.locator)

    override fun readBytes(node: MediaNode, maxBytes: Int): ByteArray = try {
        browser().readWhole(node.locator, maxBytes.toULong())
    } catch (e: CoreException) {
        reset()
        throw e
    }

    override fun release() {
        reset()
        resetThumbs()
    }
}

internal fun copyLength(wanted: Int, buffered: Int, remaining: Long): Int = minOf(minOf(wanted, buffered).toLong(), remaining).toInt()

const val SMB_SCHEME = "fernvio-smb"

fun smbUri(sourceId: String, path: String): Uri = Uri.Builder().scheme(SMB_SCHEME).authority(sourceId).path("/$path").build()

fun createBackend(context: Context, def: MediaSourceDef): MediaBackend = when (def.type) {
    SourceType.SAF -> SafBackend(context, def)
    SourceType.DEVICE -> DeviceBackend(def)
    SourceType.SMB -> SmbBackend(def)
}

@OptIn(UnstableApi::class)
class SmbDataSource(private val browserFor: (String) -> SmbBrowser?) : BaseDataSource(true) {
    private var uri: Uri? = null
    private var browser: SmbBrowser? = null
    private var handle: SmbHandle? = null
    private var position = 0L
    private var remaining = 0L
    private var buf = ByteArray(0)
    private var bufPos = 0
    private var bufLen = 0

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        try {
            val id = dataSpec.uri.authority ?: throw IOException()
            val path = dataSpec.uri.path?.removePrefix("/") ?: throw IOException()
            val b = browserFor(id) ?: throw IOException()
            val h = b.open(path)
            browser = b
            handle = h
            val size = h.size.toLong()
            if (dataSpec.position > size) throw IOException("position")
            position = dataSpec.position
            remaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) minOf(dataSpec.length, size - position) else size - position
            bufPos = 0
            bufLen = 0
            transferStarted(dataSpec)
            return remaining
        } catch (e: CoreException) {
            throw IOException(e.message, e)
        }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        if (bufPos >= bufLen) {
            val b = browser ?: throw IOException()
            val h = handle ?: throw IOException()
            val want = minOf(CHUNK.toLong(), remaining).toInt()
            val data = try {
                b.read(h.id, position.toULong(), want.toUInt())
            } catch (e: CoreException) {
                throw IOException(e.message, e)
            }
            if (data.isEmpty()) return C.RESULT_END_OF_INPUT
            buf = data
            bufPos = 0
            bufLen = data.size
        }
        val n = copyLength(length, bufLen - bufPos, remaining)
        System.arraycopy(buf, bufPos, buffer, offset, n)
        bufPos += n
        position += n
        remaining -= n
        bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        val h = handle
        val b = browser
        handle = null
        browser = null
        buf = ByteArray(0)
        if (h != null && b != null) runCatching { b.close(h.id) }
        if (uri != null) {
            uri = null
            transferEnded()
        }
    }

    private companion object {
        const val CHUNK = 512 * 1024
    }
}

@OptIn(UnstableApi::class)
fun mediaDataSourceFactory(context: Context, browserFor: (String) -> SmbBrowser?): DataSource.Factory =
    DefaultDataSource.Factory(context, DataSource.Factory { SmbDataSource(browserFor) })

class SmbMediaDataSource(private val browser: SmbBrowser, path: String) : android.media.MediaDataSource() {
    private val handle: SmbHandle = browser.open(path)

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= handle.size.toLong()) return -1
        val want = minOf(size, 1024 * 1024)
        val data = try {
            browser.read(handle.id, position.toULong(), want.toUInt())
        } catch (e: CoreException) {
            throw IOException(e.message, e)
        }
        if (data.isEmpty()) return -1
        System.arraycopy(data, 0, buffer, offset, data.size)
        return data.size
    }

    override fun getSize(): Long = handle.size.toLong()

    override fun close() {
        runCatching { browser.close(handle.id) }
    }
}
