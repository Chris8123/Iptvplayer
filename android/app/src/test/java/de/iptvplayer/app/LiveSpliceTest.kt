package de.iptvplayer.app.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.Random

class LiveSpliceTest {
    private val stream = ByteArray(1_000_000).also { Random(7).nextBytes(it) }

    private var clock = 0L

    private class PlainSearch(private val tail: ByteArray) : OverlapSearch {
        private val seen = ByteArrayOutputStream()

        override fun push(chunk: ByteArray): Int? {
            val before = seen.size()
            seen.write(chunk)
            val all = seen.toByteArray()
            for (at in maxOf(0, before - tail.size + 1)..all.size - tail.size) {
                if (tail.indices.all { all[at + it] == tail[it] }) return at + tail.size - before
            }
            return null
        }

        override fun close() = Unit
    }

    private class Panel(private val stream: ByteArray, private val restartAt: Int, private var breakAt: Int = Int.MAX_VALUE, private val error: IOException? = null, private var refusals: Int = 0) {
        var position = 0
        var connections = 1

        fun reopen() {
            connections++
            if (refusals-- > 0) throw IOException("refused")
            position = restartAt
            breakAt = Int.MAX_VALUE
        }

        fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = minOf(length, minOf(stream.size, breakAt) - position)
            if (n <= 0) {
                if (position == breakAt && error != null) throw error
                return -1
            }
            System.arraycopy(stream, position, buffer, offset, n)
            position += n
            return n
        }
    }

    private fun reader(panel: Panel, splice: LiveSplice, search: (ByteArray) -> OverlapSearch? = { PlainSearch(it) }) =
        SplicingReader(splice, search, panel::reopen, panel::read, { clock }, { clock += it }).also { it.start() }

    private fun read(reader: SplicingReader, out: ByteArrayOutputStream, bytes: Int) {
        val buffer = ByteArray(5_000)
        var left = bytes
        while (left > 0) {
            val n = reader.read(buffer, 7, minOf(left, 4_096))
            if (n < 0) return
            out.write(buffer, 7, n)
            left -= n
        }
    }

    @Test
    fun streamContinuesWithoutGapOrRepeat() {
        val splice = LiveSplice().apply { reset(true) }
        val panel = Panel(stream, 200_000)
        val reader = reader(panel, splice)
        val out = ByteArrayOutputStream()
        read(reader, out, 300_001)
        assertTrue(splice.request())
        assertTrue(splice.pending)
        read(reader, out, 200_000)
        assertEquals(LiveSplice.State.DONE, splice.takeResult())
        assertNull(splice.takeResult())
        assertTrue(splice.request())
        read(reader, out, stream.size)
        assertEquals(3, panel.connections)
        assertArrayEquals(stream, out.toByteArray())
    }

    @Test
    fun missingOverlapEndsInAnError() {
        val splice = LiveSplice().apply { reset(true) }
        val slow = object : OverlapSearch {
            override fun push(chunk: ByteArray): Int? {
                clock += 2_000
                return null
            }

            override fun close() = Unit
        }
        val reader = reader(Panel(stream, 400_000), splice) { slow }
        read(reader, ByteArrayOutputStream(), 300_000)
        splice.request()
        assertTrue(runCatching { read(reader, ByteArrayOutputStream(), 1) }.exceptionOrNull() is IOException)
        assertEquals(LiveSplice.State.NO_OVERLAP, splice.takeResult())
    }

    @Test
    fun unknownFormatsKeepTheirConnection() {
        val splice = LiveSplice().apply { reset(true) }
        val panel = Panel(stream, 0)
        val reader = reader(panel, splice) { null }
        val out = ByteArrayOutputStream()
        read(reader, out, 100_000)
        splice.request()
        read(reader, out, stream.size)
        assertEquals(LiveSplice.State.UNSUPPORTED, splice.takeResult())
        assertEquals(1, panel.connections)
        assertArrayEquals(stream, out.toByteArray())
    }

    @Test
    fun brokenConnectionsContinueAtOnce() {
        for (error in listOf(null, IOException("reset"), SocketTimeoutException())) {
            clock = 0
            val splice = LiveSplice().apply { reset(true) }
            val panel = Panel(stream, 200_000, breakAt = 300_001, error = error, refusals = 3)
            val out = ByteArrayOutputStream()
            read(reader(panel, splice), out, stream.size)
            assertArrayEquals(stream, out.toByteArray())
            assertEquals(5, panel.connections)
            assertEquals(3_500L, clock)
            assertEquals(LiveSplice.State.DONE, splice.takeResult())
        }
    }

    @Test
    fun longOutagesGiveUpInTime() {
        val splice = LiveSplice().apply { reset(true) }
        val panel = Panel(stream, 200_000, breakAt = 300_000, refusals = Int.MAX_VALUE)
        assertTrue(runCatching { read(reader(panel, splice), ByteArrayOutputStream(), stream.size) }.exceptionOrNull() is IOException)
        assertTrue(clock <= 15_000)
        assertTrue(panel.connections <= 7)
        assertEquals(LiveSplice.State.FAILED, splice.takeResult())
    }

    @Test
    fun serversThatKeepHangingUpAreNotFlooded() {
        val splice = LiveSplice().apply { reset(true) }
        val panel = Panel(stream, 200_000)
        val reader = reader(panel, splice)
        read(reader, ByteArrayOutputStream(), stream.size)
        repeat(100) { assertEquals(-1, reader.read(ByteArray(10), 0, 10)) }
        assertEquals(2, panel.connections)
        clock += 10_000
        assertEquals(-1, reader.read(ByteArray(10), 0, 10))
        assertEquals(3, panel.connections)
    }

    @Test
    fun changingTheChannelStopsTheRecovery() {
        val splice = LiveSplice().apply { reset(true) }
        val cancelled = Panel(stream, 200_000, breakAt = 300_000, error = InterruptedIOException())
        assertTrue(runCatching { read(reader(cancelled, splice), ByteArrayOutputStream(), stream.size) }.exceptionOrNull() is InterruptedIOException)
        assertEquals(1, cancelled.connections)
        val waiting = Panel(stream, 200_000, breakAt = 300_000, refusals = 9)
        val reader = SplicingReader(splice, { PlainSearch(it) }, waiting::reopen, waiting::read, { 0L }, { throw InterruptedException() }).also { it.start() }
        assertTrue(runCatching { read(reader, ByteArrayOutputStream(), stream.size) }.exceptionOrNull() is InterruptedIOException)
        assertTrue(Thread.interrupted())
        assertEquals(2, waiting.connections)
        assertFalse(splice.pending)
    }

    @Test
    fun earlyErrorsAreLeftToThePlayer() {
        val splice = LiveSplice().apply { reset(true) }
        val panel = Panel(stream, 0, breakAt = 10_000, error = IOException("reset"))
        assertTrue(runCatching { read(reader(panel, splice), ByteArrayOutputStream(), stream.size) }.exceptionOrNull() is IOException)
        assertEquals(1, panel.connections)
        assertNull(splice.takeResult())
    }

    @Test
    fun filmsKeepTheirOwnErrors() {
        val panel = Panel(stream, 0, breakAt = 300_000, error = IOException("reset"))
        assertTrue(runCatching { read(reader(panel, LiveSplice()), ByteArrayOutputStream(), stream.size) }.exceptionOrNull() is IOException)
        assertEquals(1, panel.connections)
    }

    @Test
    fun onlyLiveStreamsAreSpliced() {
        val splice = LiveSplice()
        assertFalse(splice.request())
        splice.reset(true)
        assertTrue(splice.request())
        assertFalse(splice.request())
        splice.reset(false)
        assertFalse(splice.pending)
        assertFalse(splice.begin())
    }
}
