package de.iptvplayer.app.ha

import de.iptvplayer.app.ui.formatValue
import de.iptvplayer.app.ui.gaugeFraction
import de.iptvplayer.core.HaGauge
import de.iptvplayer.core.HaNoticeIcon
import de.iptvplayer.core.HaNoticeSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Locale

class NoticeStackTest {
    private fun spec(key: String, secs: Int = 10, countdown: Int? = null) =
        HaNoticeSpec(key, key, null, "", null, null, null, HaNoticeIcon.BELL, countdown?.toUInt(), null, null, false, true, secs.toUInt())

    private fun List<HaNotice>.add(s: HaNoticeSpec, now: Long) = with(noticeOf(s, now, now), now)
    private fun List<HaNotice>.keys() = map { it.key }

    @Test
    fun heatingDoesNotRemoveTheTimer() {
        val list = emptyList<HaNotice>().add(spec("timer", 10, 120), 0).add(spec("heizung", 3), 1_000)
        assertEquals(listOf("heizung", "timer"), list.keys())
        assertEquals(listOf(false, true), list.map { it.compact })
        assertEquals(listOf(false), list.settled(5_000).map { it.compact })
        assertEquals(listOf(true), list.settled(10_000).map { it.compact })
        assertEquals(listOf("timer"), list.settled(122_999).keys())
        assertEquals(emptyList<String>(), list.settled(123_000).keys())
    }

    @Test
    fun sameKeyIsReplacedInPlace() {
        val list = emptyList<HaNotice>().add(spec("a"), 0).add(spec("b"), 0).add(spec("a", 20), 5_000)
        assertEquals(listOf("b", "a"), list.keys())
        assertEquals(25_000L, list[1].cardUntil)
    }

    @Test
    fun stackIsLimitedAndTimersStay() {
        val list = emptyList<HaNotice>().add(spec("timer", 10, 600), 0).add(spec("a"), 0).add(spec("b"), 0).add(spec("c"), 0)
        assertEquals(listOf("c", "b", "timer"), list.keys())
        var timers = emptyList<HaNotice>()
        repeat(20) { timers = timers.add(spec("t$it", 10, 600), 0) }
        assertEquals(listOf("t19", "t18", "t17"), timers.keys())
    }

    @Test
    fun nextChangeIsAlwaysAhead() {
        val list = emptyList<HaNotice>().add(spec("timer", 10, 60), 0)
        assertEquals(10_000L, list.nextChange(0))
        assertEquals(63_000L, list.nextChange(10_000))
        assertNull(list.nextChange(63_000))
    }

    @Test
    fun oldNoticesAreNotDeliveredLate() {
        val waiting = listOf(PendingNotice(spec("tuer"), 0), PendingNotice(spec("timer", 10, 60), 0))
        assertEquals(listOf("tuer", "timer"), waiting.due(59_999).map { it.spec.key })
        assertEquals(listOf("tuer"), waiting.due(60_000).map { it.spec.key })
        assertEquals(emptyList<String>(), waiting.due(PENDING_MAX_MS).map { it.spec.key })
    }

    @Test
    fun valuesAreFormattedAndLimited() {
        assertEquals("21,5\u00a0°C", formatValue(21.5, "°C", Locale.GERMANY))
        assertEquals("21", formatValue(21.0, "", Locale.GERMANY))
        assertEquals(0.5f, gaugeFraction(HaGauge(17.5, 5.0, 30.0, "", null)), 0.001f)
        assertEquals(1f, gaugeFraction(HaGauge(99.0, 5.0, 30.0, "", null)), 0f)
        assertEquals(0f, gaugeFraction(HaGauge(-99.0, 5.0, 30.0, "", null)), 0f)
    }
}
