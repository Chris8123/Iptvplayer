package de.iptvplayer.app.player

import de.iptvplayer.core.streamSplicer
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

private const val TAIL_BYTES = 64 * 1024
private const val CHUNK_BYTES = 64 * 1024
private const val MAX_SCAN_BYTES = 96L * 1024 * 1024

internal class LiveSplice {
    enum class State { IDLE, REQUESTED, RUNNING, DONE, FAILED, UNSUPPORTED }

    private val state = AtomicReference(State.IDLE)

    @Volatile var enabled = false
        private set

    val running: Boolean get() = state.get() == State.RUNNING
    val pending: Boolean get() = running || state.get() == State.REQUESTED

    fun reset(enabled: Boolean) {
        this.enabled = enabled
        state.set(State.IDLE)
    }

    fun request(): Boolean = enabled && state.compareAndSet(State.IDLE, State.REQUESTED)

    fun begin(): Boolean = state.compareAndSet(State.REQUESTED, State.RUNNING)

    fun finish(result: State) {
        state.compareAndSet(State.RUNNING, result)
    }

    fun takeResult(): State? = RESULTS.firstOrNull { state.compareAndSet(it, State.IDLE) }

    private companion object {
        val RESULTS = listOf(State.DONE, State.FAILED, State.UNSUPPORTED)
    }
}

internal interface OverlapSearch : AutoCloseable {
    fun push(chunk: ByteArray): Int?
}

internal fun coreOverlapSearch(tail: ByteArray): OverlapSearch? = streamSplicer(tail)?.let { core ->
    object : OverlapSearch {
        override fun push(chunk: ByteArray): Int? = core.push(chunk)?.toInt()
        override fun close() = core.close()
    }
}

internal class SplicingReader(
    private val splice: LiveSplice,
    private val search: (ByteArray) -> OverlapSearch?,
    private val reopen: () -> Unit,
    private val source: (ByteArray, Int, Int) -> Int,
) {
    private var recent = ByteArray(0)
    private var recentSize = 0
    private var rest = ByteArray(0)
    private var restAt = 0

    fun start() {
        recentSize = 0
        rest = ByteArray(0)
        restAt = 0
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (restAt == rest.size && splice.begin()) resume()
        val n = if (restAt < rest.size) {
            minOf(length, rest.size - restAt).also {
                System.arraycopy(rest, restAt, buffer, offset, it)
                restAt += it
            }
        } else {
            source(buffer, offset, length)
        }
        if (n > 0 && splice.enabled) remember(buffer, offset, n)
        return n
    }

    private fun remember(buffer: ByteArray, offset: Int, n: Int) {
        if (recent.isEmpty()) recent = ByteArray(2 * TAIL_BYTES)
        val size = minOf(n, TAIL_BYTES)
        if (recentSize + size > recent.size) {
            val keep = minOf(recentSize, TAIL_BYTES)
            System.arraycopy(recent, recentSize - keep, recent, 0, keep)
            recentSize = keep
        }
        System.arraycopy(buffer, offset + n - size, recent, recentSize, size)
        recentSize += size
    }

    private fun resume() {
        val overlap = search(recent.copyOfRange(maxOf(0, recentSize - TAIL_BYTES), recentSize))
        if (overlap == null) {
            splice.finish(LiveSplice.State.UNSUPPORTED)
            return
        }
        try {
            overlap.use { skipKnown(it) }
        } catch (e: Exception) {
            splice.finish(LiveSplice.State.FAILED)
            throw e
        }
        splice.finish(LiveSplice.State.DONE)
    }

    private fun skipKnown(overlap: OverlapSearch) {
        reopen()
        val chunk = ByteArray(CHUNK_BYTES)
        var scanned = 0L
        while (scanned < MAX_SCAN_BYTES) {
            val n = source(chunk, 0, chunk.size)
            if (n < 0) break
            scanned += n
            val at = overlap.push(chunk.copyOf(n)) ?: continue
            rest = chunk.copyOfRange(at, n)
            restAt = 0
            return
        }
        throw IOException("no_overlap")
    }
}
