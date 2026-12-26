package de.iptvplayer.app.player

import android.os.SystemClock
import de.iptvplayer.core.streamSplicer
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference

private const val TAIL_BYTES = 64 * 1024
private const val CHUNK_BYTES = 64 * 1024
private const val MAX_SCAN_BYTES = 96L * 1024 * 1024
private const val RECOVERY_MS = 15_000L
private const val RECOVERY_INTERVAL_MS = 10_000L
private const val FIRST_PAUSE_MS = 500L

internal class LiveSplice {
    enum class State { IDLE, REQUESTED, RUNNING, DONE, FAILED, NO_OVERLAP, UNSUPPORTED }

    private val state = AtomicReference(State.IDLE)

    @Volatile var enabled = false
        private set

    @Volatile var searching = false
    @Volatile var lastDataMs = 0L
    @Volatile var disconnect: (() -> Unit)? = null

    val pending: Boolean get() = state.get().let { it == State.REQUESTED || it == State.RUNNING }

    fun reset(enabled: Boolean) {
        this.enabled = enabled
        searching = false
        state.set(State.IDLE)
    }

    fun disable() {
        enabled = false
    }

    fun request(): Boolean = enabled && state.compareAndSet(State.IDLE, State.REQUESTED)

    fun begin(): Boolean = state.compareAndSet(State.REQUESTED, State.RUNNING)

    fun beginRecovery(): Boolean = enabled && (state.compareAndSet(State.IDLE, State.RUNNING) || state.compareAndSet(State.DONE, State.RUNNING))

    fun finish(result: State) {
        searching = false
        state.compareAndSet(State.RUNNING, result)
    }

    fun takeResult(): State? = RESULTS.firstOrNull { state.compareAndSet(it, State.IDLE) }

    private companion object {
        val RESULTS = listOf(State.DONE, State.FAILED, State.NO_OVERLAP, State.UNSUPPORTED)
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

private class NoOverlapException : IOException("no_overlap")

private fun isCancelled(error: IOException): Boolean = Thread.currentThread().isInterrupted ||
    generateSequence<Throwable>(error) { it.cause }.any { it is InterruptedIOException && it !is SocketTimeoutException }

internal class SplicingReader(
    private val splice: LiveSplice,
    private val search: (ByteArray) -> OverlapSearch?,
    private val reopen: () -> Unit,
    private val source: (ByteArray, Int, Int) -> Int,
    private val now: () -> Long = SystemClock::elapsedRealtime,
    private val pause: (Long) -> Unit = Thread::sleep,
) {
    private var recent = ByteArray(0)
    private var recentSize = 0
    private var rest = ByteArray(0)
    private var restAt = 0
    private var recoveredAt: Long? = null

    fun start() {
        recentSize = 0
        rest = ByteArray(0)
        restAt = 0
        splice.lastDataMs = now()
    }

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (restAt == rest.size && splice.begin()) resume()
        val n = if (restAt < rest.size) takeRest(buffer, offset, length) else receive(buffer, offset, length)
        if (n > 0) splice.lastDataMs = now()
        if (n > 0 && splice.enabled) remember(buffer, offset, n)
        return n
    }

    private fun takeRest(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = minOf(length, rest.size - restAt)
        System.arraycopy(rest, restAt, buffer, offset, n)
        restAt += n
        return n
    }

    private fun receive(buffer: ByteArray, offset: Int, length: Int): Int {
        val failure = try {
            val n = source(buffer, offset, length)
            if (n >= 0) return n
            null
        } catch (e: IOException) {
            if (isCancelled(e)) throw e
            e
        }
        if ((splice.begin() || (mayRecover() && splice.beginRecovery())) && resume()) {
            return if (restAt < rest.size) takeRest(buffer, offset, length) else source(buffer, offset, length)
        }
        throw failure ?: return -1
    }

    private fun mayRecover(): Boolean = recentSize >= TAIL_BYTES && (recoveredAt?.let { now() - it >= RECOVERY_INTERVAL_MS } ?: true)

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

    private fun finish(result: LiveSplice.State) {
        recoveredAt = now()
        splice.finish(result)
    }

    private fun resume(): Boolean {
        val tail = recent.copyOfRange(maxOf(0, recentSize - TAIL_BYTES), recentSize)
        val deadline = now() + RECOVERY_MS
        var wait = FIRST_PAUSE_MS
        while (true) {
            val overlap = search(tail)
            if (overlap == null) {
                finish(LiveSplice.State.UNSUPPORTED)
                return false
            }
            try {
                overlap.use { skipKnown(it, deadline) }
                finish(LiveSplice.State.DONE)
                return true
            } catch (e: IOException) {
                val result = when {
                    isCancelled(e) -> LiveSplice.State.IDLE
                    e is NoOverlapException -> LiveSplice.State.NO_OVERLAP
                    now() + wait >= deadline -> LiveSplice.State.FAILED
                    else -> null
                }
                if (result != null) {
                    finish(result)
                    throw e
                }
            }
            sleep(wait)
            wait *= 2
        }
    }

    private fun sleep(ms: Long) {
        try {
            pause(ms)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            finish(LiveSplice.State.IDLE)
            throw InterruptedIOException()
        }
    }

    private fun skipKnown(overlap: OverlapSearch, deadline: Long) {
        splice.searching = false
        reopen()
        val chunk = ByteArray(CHUNK_BYTES)
        var scanned = 0L
        while (scanned < MAX_SCAN_BYTES && now() < deadline) {
            val n = source(chunk, 0, chunk.size)
            if (n < 0) throw IOException("stream_ended")
            splice.searching = true
            scanned += n
            val at = overlap.push(chunk.copyOf(n)) ?: continue
            rest = chunk.copyOfRange(at, n)
            restAt = 0
            return
        }
        throw NoOverlapException()
    }
}
