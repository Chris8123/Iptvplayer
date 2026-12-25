package de.iptvplayer.app.player

import android.os.SystemClock
import android.app.Activity
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.LocalActivity
import androidx.annotation.OptIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import kotlin.math.abs

private const val SAMPLES = 75
private const val MAX_MEASUREMENTS = 20
private const val EXACT = 0.0005f
private const val MAX_USUAL_RATE = 61f
private val FRAME_RATES = floatArrayOf(23.976f, 24f, 25f, 29.97f, 30f, 50f, 59.94f, 60f)

private const val SETTLE_MS = 10_000L

object DisplaySwitch {
    @Volatile private var at: Long? = null

    fun started(now: Long = SystemClock.elapsedRealtime()) {
        at = now
    }

    fun settling(now: Long = SystemClock.elapsedRealtime()): Boolean = at?.let { now - it in 0 until SETTLE_MS } ?: false
}

internal fun detectFrameRate(timesUs: List<Long>): Float? {
    val gaps = timesUs.zipWithNext { a, b -> b - a }.filter { it in 5_000L..100_000L }.sorted()
    if (gaps.size < timesUs.size / 2 || gaps.isEmpty()) return null
    val median = gaps[gaps.size / 2]
    val fps = (1_000_000 / gaps.filter { abs(it - median) * 5 <= median }.average()).toFloat()
    return FRAME_RATES.minBy { abs(it - fps) }.takeIf { abs(it - fps) / it < 0.02f }
}

private fun mismatch(rate: Float, fps: Float): Float = (1..5).minOf { abs(rate - fps * it) / rate }

internal fun pickRefreshRate(rates: List<Float>, current: Float, fps: Float): Float? {
    if (mismatch(current, fps) < EXACT) return null
    val best = rates.filter { mismatch(it, fps) < 0.002f }
        .minWithOrNull(compareBy<Float>({ it > MAX_USUAL_RATE }, { mismatch(it, fps) > EXACT }, { if (it > MAX_USUAL_RATE) it else -it }))
    return best?.takeIf { mismatch(current, fps) >= 0.002f || mismatch(it, fps) < EXACT }
}

private fun applyDisplayMode(activity: Activity, fps: Float) {
    @Suppress("DEPRECATION")
    val display = (if (Build.VERSION.SDK_INT >= 30) activity.display else activity.windowManager.defaultDisplay) ?: return
    val current = display.mode
    val modes = display.supportedModes.filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
    val rate = pickRefreshRate(modes.map { it.refreshRate }, current.refreshRate, fps) ?: return
    preferMode(activity, modes.first { it.refreshRate == rate }.modeId)
}

private fun preferMode(activity: Activity, id: Int) {
    val attributes = activity.window.attributes
    if (attributes.preferredDisplayModeId == id) return
    DisplaySwitch.started()
    attributes.preferredDisplayModeId = id
    activity.window.attributes = attributes
}

@OptIn(UnstableApi::class)
@Composable
internal fun MatchFrameRate(player: ExoPlayer?, content: String?, enabled: Boolean) {
    val activity = LocalActivity.current
    DisposableEffect(player, content, enabled) {
        if (activity == null) return@DisposableEffect onDispose { }
        if (!enabled) preferMode(activity, 0)
        if (!enabled || player == null || content == null) return@DisposableEffect onDispose { }
        val main = Handler(Looper.getMainLooper())
        val times = ArrayList<Long>(SAMPLES)
        var measurements = 0
        val listener = VideoFrameMetadataListener { presentationTimeUs, _, _, _ ->
            if (measurements < MAX_MEASUREMENTS) {
                times += presentationTimeUs
                if (times.size == SAMPLES) {
                    val fps = detectFrameRate(times)
                    times.clear()
                    measurements = if (fps == null) measurements + 1 else MAX_MEASUREMENTS
                    if (fps != null) main.post { applyDisplayMode(activity, fps) }
                }
            }
        }
        player.setVideoFrameMetadataListener(listener)
        onDispose {
            player.clearVideoFrameMetadataListener(listener)
            main.removeCallbacksAndMessages(null)
        }
    }
    DisposableEffect(activity) { onDispose { activity?.let { preferMode(it, 0) } } }
}
