package de.iptvplayer.app.ha

import android.graphics.Bitmap
import de.iptvplayer.core.HaNoticeSpec

internal const val MAX_NOTICES = 3
internal const val MAX_PENDING = 3
internal const val PENDING_MAX_MS = 30 * 60_000L
private const val COUNTDOWN_LINGER_MS = 3_000L

data class HaCountdown(val total: Int, val endsAt: Long) {
    fun remaining(now: Long): Int = ((endsAt - now + 999) / 1000).coerceIn(0L, total.toLong()).toInt()
}

data class HaNotice(
    val spec: HaNoticeSpec,
    val countdown: HaCountdown?,
    val cardUntil: Long,
    val image: Bitmap? = null,
    val replay: Boolean = false,
    val compact: Boolean = false,
) {
    val key: String get() = spec.key
    val endsAt: Long get() = countdown?.let { it.endsAt + COUNTDOWN_LINGER_MS } ?: cardUntil
}

internal data class PendingNotice(val spec: HaNoticeSpec, val at: Long)

internal fun noticeOf(spec: HaNoticeSpec, receivedAt: Long, now: Long): HaNotice = HaNotice(
    spec,
    spec.countdownSecs?.toInt()?.let { HaCountdown(it, receivedAt + it * 1000L) },
    now + spec.seconds.toLong() * 1000,
)

internal fun List<HaNotice>.settled(now: Long): List<HaNotice> =
    filter { it.endsAt > now }.mapIndexed { i, n -> n.copy(compact = n.countdown != null && (i > 0 || n.cardUntil <= now)) }

internal fun List<HaNotice>.with(n: HaNotice, now: Long): List<HaNotice> {
    val at = indexOfFirst { it.key == n.key }
    val list = if (at >= 0) toMutableList().also { it[at] = n } else listOf(n) + this
    val dropped = if (list.size > MAX_NOTICES) list.drop(1).lastOrNull { it.countdown == null } ?: list.last() else null
    return (if (dropped == null) list else list - dropped).settled(now)
}

internal fun List<HaNotice>.nextChange(now: Long): Long? = flatMap { listOf(it.cardUntil, it.endsAt) }.filter { it > now }.minOrNull()

internal fun List<PendingNotice>.due(now: Long): List<PendingNotice> = filter { p ->
    val limit = p.spec.countdownSecs?.let { it.toLong() * 1000 } ?: PENDING_MAX_MS
    now - p.at < minOf(limit, PENDING_MAX_MS)
}
