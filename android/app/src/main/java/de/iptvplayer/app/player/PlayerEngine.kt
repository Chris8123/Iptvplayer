package de.iptvplayer.app.player

import de.iptvplayer.app.isTv
import androidx.media3.common.AudioAttributes
import de.iptvplayer.app.IptvApp
import de.iptvplayer.app.R
import de.iptvplayer.app.str
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import de.iptvplayer.core.PlayerSettings
import de.iptvplayer.core.StreamSource
import de.iptvplayer.core.liveSpeed
import de.iptvplayer.core.streamRedirectAllowed
import de.iptvplayer.core.streamUrlAllowed
import okhttp3.Dns
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

private data class BufferProfile(val minMs: Int, val maxMs: Int, val startMs: Int, val rebufferMs: Int)

private val BUFFER_PROFILES = listOf(
    BufferProfile(10_000, 30_000, 1_000, 2_500),
    BufferProfile(15_000, 50_000, 2_500, 5_000),
    BufferProfile(30_000, 90_000, 5_000, 10_000),
)

private val RECONNECT_DELAYS_MS = longArrayOf(500, 1_000, 2_000, 3_000, 5_000, 5_000, 8_000, 10_000, 10_000, 15_000, 15_000, 20_000)

private const val STALL_TIMEOUT_MS = 20_000L

private const val LIPSYNC_RAMP_PERCENT = 8L

private const val DRAIN_CHECK_MS = 1_000L
private const val DRAIN_PEAK_MS = 8_000L
private const val DRAIN_LOW_MS = 2_000L
private const val SPLICE_LOW_MS = 5_000L
private const val SILENT_LOW_MS = 10_000L
private const val SILENT_MS = 5_000L
private const val MAX_SPLICE_FAILURES = 2
private const val DRAIN_MIN_INTERVAL_MS = 30_000L

private const val STABLE_AFTER_MS = 15_000L

enum class EngineStatus { IDLE, CONNECTING, PLAYING, RECONNECTING, FAILED }

data class EngineState(
    val status: EngineStatus = EngineStatus.IDLE,
    val attempt: Int = 0,
    val error: String? = null,
)

@OptIn(UnstableApi::class)
class PlayerEngine(
    private val context: Context,
    val settings: PlayerSettings,
    onStateChange: (EngineState) -> Unit,
) {
    private var status = EngineStatus.IDLE
    private val onState: (EngineState) -> Unit = { st -> status = st.status; onStateChange(st) }

    @Volatile var audioDelayUs: Long = 0

    @Volatile var audioOutput: String? = null
        private set

    val bandwidthMeter: DefaultBandwidthMeter = DefaultBandwidthMeter.Builder(context).build()
    var videoDecoderName: String? = null; private set
    private var droppedBefore = 0L
    val droppedFrames: Long get() = (droppedBefore + droppedNow()).coerceAtLeast(0)
    var reconnects: Int = 0; private set
    var seamlessReconnects: Int = 0; private set
    private val splice = LiveSplice()
    private var spliceFailures = 0

    private val handler = Handler(Looper.getMainLooper())
    private val defaultUserAgent = "IPTVPlayer/" + (context.applicationContext as IptvApp).updater.currentVersion
    private var source: StreamSource? = null
    private var forceHls = false
    private var audioFallback = false
    private var attempt = 0
    private var released = false

    private var isVod = false
    private var resumeAtMs: Long = C.TIME_UNSET

    var onEnded: (() -> Unit)? = null

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)

        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> {
                val addresses = Dns.SYSTEM.lookup(hostname)
                if (addresses.any(::isDeviceLocal)) throw java.net.UnknownHostException(BLOCKED_TARGET)
                return addresses
            }
        })

        .addInterceptor { chain ->
            splice.disconnect = chain.call()::cancel
            chain.proceed(chain.request())
        }
        .addNetworkInterceptor { chain ->
            val req = chain.request()
            if (!streamUrlAllowed(req.url.toString())) throw IOException(BLOCKED_TARGET)
            val resp = chain.proceed(req)
            val location = resp.header("Location")
            if (resp.isRedirect && location != null && !streamRedirectAllowed(req.url.toString(), location)) {
                resp.close()
                throw IOException(BLOCKED_REDIRECT)
            }
            resp
        }
        .build()

    private val dataSourceFactory = OkHttpDataSource.Factory(http)

    val timeshiftDir: java.io.File = java.io.File(context.cacheDir, "timeshift")

    private val mixedFactory = DataSource.Factory { LocalOrNetworkDataSource(dataSourceFactory.createDataSource(), timeshiftDir, splice) }

    private fun buildPlayer(): ExoPlayer {
        val preferSw = settings.preferSoftwareDecoder
        val codecSelector = MediaCodecSelector { mime, secure, tunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            if (preferSw) all.sortedBy { !it.softwareOnly } else all
        }
        val renderers = object : Mp2RenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
                val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)
                    ?: error("Kein AudioSink")

                return object : ForwardingAudioSink(sink) {
                    private var appliedUs = 0L
                    private var lastPosUs = AudioSink.CURRENT_POSITION_NOT_SET

                    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
                        val pos = super.getCurrentPositionUs(sourceEnded)
                        if (pos == AudioSink.CURRENT_POSITION_NOT_SET) return pos
                        val target = audioDelayUs
                        val last = lastPosUs
                        if (last != AudioSink.CURRENT_POSITION_NOT_SET && pos > last && appliedUs != target) {
                            val step = (pos - last) * LIPSYNC_RAMP_PERCENT / 100
                            appliedUs = if (target > appliedUs) minOf(target, appliedUs + step) else maxOf(target, appliedUs - step)
                        }
                        lastPosUs = pos
                        return pos + appliedUs
                    }

                    override fun flush() {
                        super.flush()
                        appliedUs = 0
                        lastPosUs = AudioSink.CURRENT_POSITION_NOT_SET
                    }
                }
            }
        }
            .setMediaCodecSelector(codecSelector)
            .setEnableDecoderFallback(true)

        val b = BUFFER_PROFILES[settings.bufferProfile.toInt().coerceIn(0, BUFFER_PROFILES.lastIndex)]
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(b.minMs, b.maxMs, b.startMs, b.rebufferMs)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()

        val extractors = DefaultExtractorsFactory()

            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
        val dataSource = mixedFactory
        val mediaSources = DefaultMediaSourceFactory(context, extractors)
            .setDataSourceFactory(dataSource)

            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(6))

        return ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setMediaSourceFactory(mediaSources)
            .setHandleAudioBecomingNoisy(!context.isTv())
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
            .build()
            .also { p ->
                p.addListener(listener)
                p.addAnalyticsListener(analytics)
            }
    }

    private val analytics = object : AnalyticsListener {
        override fun onVideoDisabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
            decoderCounters.ensureUpdated()
            droppedBefore += decoderCounters.droppedBufferCount
        }

        override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, config: AudioSink.AudioTrackConfig) {
            audioOutput = audioOutputLabel(config.encoding, Integer.bitCount(config.channelConfig))
        }
        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            videoDecoderName = decoderName
        }
    }

    private fun droppedNow(): Long = player.videoDecoderCounters?.let { it.ensureUpdated(); it.droppedBufferCount.toLong() } ?: 0L

    private var bufferPeakMs = 0L
    private var bufferPeakAtMs = 0L
    private var pace = 1f
    private var lastDrainReconnectMs = 0L
    private val drainWatch = object : Runnable {
        override fun run() {
            val src = source
            if (released || src == null) return
            handler.postDelayed(this, DRAIN_CHECK_MS)
            if (isVod || src.isHls || forceHls || player.playbackState != Player.STATE_READY || !player.playWhenReady) return
            val buffered = player.totalBufferedDuration
            val now = android.os.SystemClock.elapsedRealtime()
            when (splice.takeResult()) {
                LiveSplice.State.DONE -> {
                    seamlessReconnects++
                    spliceFailures = 0
                    bufferPeakMs = 0
                    lastDrainReconnectMs = now
                }
                LiveSplice.State.FAILED -> lastDrainReconnectMs = 0
                LiveSplice.State.NO_OVERLAP -> {
                    spliceFailed()
                    lastDrainReconnectMs = 0
                }
                LiveSplice.State.UNSUPPORTED -> {
                    splice.disable()
                    lastDrainReconnectMs = 0
                }
                else -> Unit
            }
            if (buffered >= bufferPeakMs) {
                bufferPeakMs = buffered
                bufferPeakAtMs = now
            }
            val due = bufferPeakMs >= DRAIN_PEAK_MS && now - lastDrainReconnectMs >= DRAIN_MIN_INTERVAL_MS
            val silent = now - splice.lastDataMs >= SILENT_MS
            if (due && buffered < (if (silent) SILENT_LOW_MS else SPLICE_LOW_MS) && splice.request()) {
                lastDrainReconnectMs = now
                if (silent) splice.disconnect?.invoke()
                return
            }
            if (buffered < DRAIN_LOW_MS && (due || splice.pending)) {
                if (splice.searching) spliceFailed()
                lastDrainReconnectMs = now
                reconnects++
                startSource(keepAttempt = false)
                return
            }
            setPace(liveSpeed(buffered.toUInt(), bufferPeakMs.toUInt(), (now - bufferPeakAtMs).toUInt(), pace < 1f))
        }
    }

    private fun spliceFailed() {
        if (++spliceFailures >= MAX_SPLICE_FAILURES) splice.disable()
    }

    private fun setPace(speed: Float) {
        if (speed == pace) return
        pace = speed
        player.setPlaybackSpeed(speed)
    }

    private val stableRunnable = Runnable { attempt = 0 }
    private val stallRunnable = Runnable { if (!released && source != null && player.playWhenReady) scheduleReconnect(str(R.string.stream_stalled)) }
    private val reconnectRunnable = Runnable { startSource(keepAttempt = true) }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            handler.removeCallbacks(stallRunnable)
            when (state) {
                Player.STATE_READY -> {
                    handler.removeCallbacks(stableRunnable)
                    handler.postDelayed(stableRunnable, STABLE_AFTER_MS)
                    onState(EngineState(EngineStatus.PLAYING))
                }
                Player.STATE_BUFFERING -> {
                    handler.removeCallbacks(stableRunnable)
                    if (player.playWhenReady) handler.postDelayed(stallRunnable, STALL_TIMEOUT_MS)
                }

                Player.STATE_ENDED -> if (isVod) onEnded?.invoke() else scheduleReconnect(str(R.string.stream_ended))
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (!audioFallback && isAudioFailure(error)) {
                audioFallback = true
                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                    .setPreferredAudioMimeTypes(*SAFE_AUDIO_MIME_TYPES)
                    .build()
            }
            if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED && !forceHls && source?.isHls == false) {
                forceHls = true
                startSource(keepAttempt = true)
                return
            }
            if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                player.seekToDefaultPosition()
                player.prepare()
                return
            }
            scheduleReconnect(describe(error))
        }
    }

    val player: ExoPlayer = buildPlayer()

    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val netCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post {
                if (released || source == null) return@post
                if (status == EngineStatus.FAILED || status == EngineStatus.RECONNECTING) {
                    if (isVod && player.currentPosition > 0) resumeAtMs = player.currentPosition
                    attempt = 1
                    startSource(keepAttempt = true)
                }
            }
        }
    }

    init {
        runCatching { connectivity?.registerDefaultNetworkCallback(netCallback) }
    }

    fun playTimeshift(playlistPath: String) {
        play(StreamSource(android.net.Uri.fromFile(java.io.File(playlistPath)).toString(), true, null, null), windowStart = true)
    }

    fun play(src: StreamSource, vod: Boolean = false, startMs: Long = C.TIME_UNSET, windowStart: Boolean = false) {
        isVod = vod
        resumeAtMs = when {
            windowStart -> 0
            vod && startMs > 0 -> startMs
            else -> C.TIME_UNSET
        }
        source = src
        forceHls = false
        if (audioFallback) {
            audioFallback = false
            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setPreferredAudioMimeTypes().build()
        }
        attempt = 0
        droppedBefore = -droppedNow()
        reconnects = 0
        seamlessReconnects = 0
        spliceFailures = 0
        videoDecoderName = null
        startSource(keepAttempt = false)

        if (windowStart) resumeAtMs = C.TIME_UNSET
    }

    private fun startSource(keepAttempt: Boolean) {
        val src = source ?: return
        if (released) return
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(stallRunnable)
        handler.removeCallbacks(drainWatch)
        bufferPeakMs = 0
        setPace(1f)
        splice.reset(!isVod && !src.isHls && !forceHls && spliceFailures < MAX_SPLICE_FAILURES)
        handler.postDelayed(drainWatch, DRAIN_CHECK_MS)
        dataSourceFactory.setUserAgent(src.userAgent ?: defaultUserAgent)
        dataSourceFactory.setDefaultRequestProperties(src.referrer?.let { mapOf("Referer" to it) } ?: emptyMap())
        val item = MediaItem.Builder()
            .setUri(src.url)
            .apply { if (src.isHls || forceHls) setMimeType(MimeTypes.APPLICATION_M3U8) }
            .build()
        onState(EngineState(if (keepAttempt && attempt > 0) EngineStatus.RECONNECTING else EngineStatus.CONNECTING, attempt))
        if (resumeAtMs != C.TIME_UNSET) player.setMediaItem(item, resumeAtMs) else player.setMediaItem(item)
        player.prepare()
        player.playWhenReady = true
    }

    private fun scheduleReconnect(reason: String) {
        if (released || source == null) return
        handler.removeCallbacks(stableRunnable)
        handler.removeCallbacks(reconnectRunnable)
        if (attempt >= RECONNECT_DELAYS_MS.size) {
            player.stop()
            onState(EngineState(EngineStatus.FAILED, attempt, reason))
            return
        }

        if (isVod && player.currentPosition > 0) resumeAtMs = player.currentPosition
        val delay = RECONNECT_DELAYS_MS[attempt]
        attempt++
        reconnects++
        onState(EngineState(EngineStatus.RECONNECTING, attempt, reason))
        handler.postDelayed(reconnectRunnable, delay)
    }

    fun stop() {
        handler.removeCallbacksAndMessages(null)
        player.stop()
        onState(EngineState(EngineStatus.IDLE))
    }

    fun release() {
        released = true
        runCatching { connectivity?.unregisterNetworkCallback(netCallback) }
        handler.removeCallbacksAndMessages(null)
        player.release()
        val client = http
        Thread {
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }.apply { isDaemon = true; name = "http-release" }.start()
    }

    companion object {
        private const val BLOCKED_REDIRECT = "blocked_redirect"
        private const val BLOCKED_TARGET = "blocked_target"

        fun describe(e: PlaybackException): String {
            val cause = e.cause
            return when {
                cause is HttpDataSource.InvalidResponseCodeException -> when (cause.responseCode) {
                    401, 403 -> str(R.string.access_denied_http_maximum_connections, cause.responseCode)
                    404 -> str(R.string.channel_not_found_http_404)
                    else -> str(R.string.server_error_http, cause.responseCode)
                }
                e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> str(R.string.no_connection_to_the_server)
                e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> str(R.string.connection_timed_out)
                e.errorCode in 3000..3999 -> str(R.string.stream_format_is_unsupported_or)
                e.errorCode in 4000..4999 -> str(R.string.decoder_error_switch_to_software)
                generateSequence(e as Throwable) { it.cause }.any { it.message == BLOCKED_REDIRECT } -> str(R.string.insecure_redirect_blocked)
                generateSequence(e as Throwable) { it.cause }.any { it.message == BLOCKED_TARGET } -> str(R.string.target_address_is_not_allowed)
                else -> str(R.string.playback_error, e.errorCodeName)
            }
        }
    }
}

private val SAFE_AUDIO_MIME_TYPES = arrayOf(MimeTypes.AUDIO_AAC, MimeTypes.AUDIO_MPEG_L2, MimeTypes.AUDIO_MPEG)

internal fun isAudioFailure(e: PlaybackException): Boolean {
    if (e.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
        e.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED) return true
    val mime = (e as? ExoPlaybackException)?.takeIf { it.type == ExoPlaybackException.TYPE_RENDERER }?.rendererFormat?.sampleMimeType
    return mime != null && MimeTypes.isAudio(mime)
}

internal fun audioOutputLabel(encoding: Int, channels: Int): String = when (encoding) {
    C.ENCODING_AC3 -> str(R.string.dolby_digital_hdmi)
    C.ENCODING_E_AC3 -> "Dolby Digital Plus → HDMI"
    C.ENCODING_E_AC3_JOC -> "Dolby Atmos → HDMI"
    C.ENCODING_AC4 -> "Dolby AC-4 → HDMI"
    C.ENCODING_DTS, C.ENCODING_DTS_HD, C.ENCODING_DTS_UHD_P2 -> "DTS → HDMI"
    C.ENCODING_DOLBY_TRUEHD -> "Dolby TrueHD → HDMI"
    else -> when (channels) {
        1 -> "PCM Mono"
        2 -> "PCM Stereo"
        6 -> "PCM 5.1"
        8 -> "PCM 7.1"
        else -> str(R.string.pcm_channels, channels)
    }
}

internal fun isDeviceLocal(a: java.net.InetAddress): Boolean {
    if (a.isLoopbackAddress || a.isLinkLocalAddress || a.isAnyLocalAddress || a.isMulticastAddress) return true
    val b = a.address
    if (b.size == 4) return b[0].toInt() == 0 || b.all { it.toInt() == -1 }
    val compat = b.copyOfRange(0, 12).all { it.toInt() == 0 } && !b.copyOfRange(12, 16).all { it.toInt() == 0 }
    return compat && isDeviceLocal(java.net.InetAddress.getByAddress(b.copyOfRange(12, 16)))
}

@OptIn(UnstableApi::class)
private class LocalOrNetworkDataSource(private val network: DataSource, private val allowedDir: java.io.File, splice: LiveSplice) : DataSource {
    private val file = FileDataSource()
    private var current: DataSource? = null
    private var spec: DataSpec? = null
    private val reader = SplicingReader(splice, ::coreOverlapSearch, ::reopen, network::read)

    private fun reopen() {
        network.close()
        network.open(checkNotNull(spec))
    }

    override fun addTransferListener(transferListener: TransferListener) {
        network.addTransferListener(transferListener)
        file.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        val target = if (uri.scheme == "file") {
            val path = java.io.File(uri.path ?: "").canonicalFile
            val dir = allowedDir.canonicalFile
            if (!path.path.startsWith(dir.path + java.io.File.separator)) throw IOException(str(R.string.local_file_not_allowed))
            file
        } else {
            network
        }
        current = target
        spec = dataSpec
        reader.start()
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = when (val source = current) {
        null -> C.RESULT_END_OF_INPUT
        network -> reader.read(buffer, offset, length)
        else -> source.read(buffer, offset, length)
    }

    override fun getUri(): android.net.Uri? = current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()

    override fun close() {
        current?.close()
        current = null
    }
}
