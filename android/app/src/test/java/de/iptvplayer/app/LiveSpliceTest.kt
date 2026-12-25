package de.iptvplayer.app.player

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Random

class LiveSpliceTest {
    private val stream = ByteArray(1_000_000).also { Random(7).nextBytes(it) }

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

    private class Panel(private val stream: ByteArray, private val restartAt: Int, private val end: Int = stream.size) {
        var position = 0
        var connections = 1

        fun reopen() {
            connections++
            position = restartAt
        }

        fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val n = minOf(length, end - position)
            if (n <= 0) return -1
            System.arraycopy(stream, position, buffer, offset, n)
            position += n
            return n
        }
    }

    private fun reader(panel: Panel, splice: LiveSplice, search: (ByteArray) -> OverlapSearch? = { PlainSearch(it) }) =
        SplicingReader(splice, search, panel::reopen, panel::read).also { it.start() }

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
        val reader = reader(Panel(stream, 400_000), splice)
        read(reader, ByteArrayOutputStream(), 300_000)
        splice.request()
        assertTrue(runCatching { read(reader, ByteArrayOutputStream(), 1) }.exceptionOrNull() is IOException)
        assertEquals(LiveSplice.State.FAILED, splice.takeResult())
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
