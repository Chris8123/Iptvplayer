package de.iptvplayer.app.player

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
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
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
import de.iptvplayer.core.streamRedirectAllowed
import de.iptvplayer.core.streamUrlAllowed
import okhttp3.OkHttpClient
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Puffer-Profile: Start-Puffer gegen Umschaltzeit. */
private data class BufferProfile(val minMs: Int, val maxMs: Int, val startMs: Int, val rebufferMs: Int)

private val BUFFER_PROFILES = listOf(
    BufferProfile(10_000, 30_000, 1_000, 2_500),   // Schnell umschalten
    BufferProfile(15_000, 50_000, 2_500, 5_000),   // Ausgewogen
    BufferProfile(30_000, 90_000, 5_000, 10_000),  // Maximale Stabilität
)

/** Wartezeiten zwischen Wiederverbindungsversuchen (danach Fehlermeldung). */
private val RECONNECT_DELAYS_MS = longArrayOf(500, 1_000, 2_000, 3_000, 5_000, 5_000, 8_000, 10_000, 10_000, 15_000, 15_000, 20_000)

/** Hängt die Wiedergabe so lange im Puffern, wird neu verbunden. */
private const val STALL_TIMEOUT_MS = 20_000L
/** Lip-Sync-Versatz wird mit höchstens 8 % der Spielzeit eingeblendet (Bild läuft kurz 8 % schneller/langsamer). */
private const val LIPSYNC_RAMP_PERCENT = 8L

/**
 * Live-TS: Manche Panels schicken pro Verbindung erst einen schnellen Anfangsschub und
 * danach etwas langsamer als Echtzeit. Der Puffer läuft dann langsam leer, eine neue
 * Verbindung füllt ihn sofort wieder. Deshalb: Fällt der Puffer nach einem Höchststand
 * von [DRAIN_PEAK_MS] unter [DRAIN_LOW_MS], wird neu verbunden, bevor das Bild steht
 * (höchstens alle [DRAIN_MIN_INTERVAL_MS], um das Panel nicht zu belasten).
 */
private const val DRAIN_CHECK_MS = 1_000L
private const val DRAIN_PEAK_MS = 8_000L
private const val DRAIN_LOW_MS = 2_000L
private const val DRAIN_MIN_INTERVAL_MS = 30_000L

/** So lange muss ein Stream laufen, bis der Fehlerzähler zurückgesetzt wird. */
private const val STABLE_AFTER_MS = 15_000L

enum class EngineStatus { IDLE, CONNECTING, PLAYING, RECONNECTING, FAILED }

data class EngineState(
    val status: EngineStatus = EngineStatus.IDLE,
    val attempt: Int = 0,
    val error: String? = null,
)

/**
 * ExoPlayer mit Live-TV-Einstellungen: Puffer-Profile, Hardware/Software-Decoder,
 * Audio-Versatz (Lip-Sync) und automatischem Wiederverbinden.
 */
@OptIn(UnstableApi::class)
class PlayerEngine(
    private val context: Context,
    val settings: PlayerSettings,
    onStateChange: (EngineState) -> Unit,
) {
    /** Letzter gemeldeter Zustand (für die Netz-Rückkehr). */
    private var status = EngineStatus.IDLE
    private val onState: (EngineState) -> Unit = { st -> status = st.status; onStateChange(st) }
    /** Audio-Versatz in µs. Positiv = Ton später. Wird live übernommen. */
    @Volatile var audioDelayUs: Long = 0

    /** Aktuelle Tonausgabe, z. B. „Dolby Digital Plus → HDMI“ oder „PCM 5.1“ (`null` = noch keine). */
    @Volatile var audioOutput: String? = null
        private set

    val bandwidthMeter: DefaultBandwidthMeter = DefaultBandwidthMeter.Builder(context).build()
    var videoDecoderName: String? = null; private set
    var droppedFrames: Long = 0; private set
    var reconnects: Int = 0; private set

    private val handler = Handler(Looper.getMainLooper())
    private var source: StreamSource? = null
    private var forceHls = false
    private var attempt = 0
    private var released = false
    /** Film/Folge: hat ein Ende, wird bei Neuverbindung an der letzten Stelle fortgesetzt. */
    private var isVod = false
    private var resumeAtMs: Long = C.TIME_UNSET
    /** Wird aufgerufen, wenn ein Film/eine Folge zu Ende ist. */
    var onEnded: (() -> Unit)? = null

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        // Kommen 15 s lang keine Daten, gilt die Verbindung als tot → neu verbinden.
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        // Jede Anfrage (auch HLS-Segmente/-Schlüssel) und jede Weiterleitung prüft der
        // Rust-Kern: nur http/https, nicht aufs Gerät selbst, kein HTTPS→HTTP.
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

    /** Lokaler Timeshift-Puffer: Nur Dateien in diesem Ordner dürfen gelesen werden. */
    val timeshiftDir: java.io.File = java.io.File(context.cacheDir, "timeshift")

    /**
     * Netz über OkHttp (mit Rust-Prüfung jeder Adresse); `file://` nur für den
     * Timeshift-Ordner. So kann eine fremde HLS-Liste keine anderen App-Dateien öffnen.
     */
    private val mixedFactory = DataSource.Factory { LocalOrNetworkDataSource(dataSourceFactory.createDataSource(), timeshiftDir) }

    private fun buildPlayer(): ExoPlayer {
        val preferSw = settings.preferSoftwareDecoder
        val codecSelector = MediaCodecSelector { mime, secure, tunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            if (preferSw) all.sortedBy { !it.softwareOnly } else all
        }
        val renderers = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParams: Boolean): AudioSink {
                val sink = super.buildAudioSink(context, enableFloatOutput, enableAudioOutputPlaybackParams)
                    ?: error("Kein AudioSink")
                // Lip-Sync: Die Audio-Uhr steuert das Bild. Wird die gemeldete Position um
                // den Versatz verschoben, läuft das Bild entsprechend früher/später.
                // Der Versatz wird nach dem Start (und nach Spulen/Umschalten) langsam
                // eingeblendet statt auf einmal: Ein Sprung der Uhr ließ das Bild kurz stehen
                // (negativer Versatz, die Uhr darf nicht rückwärts laufen) oder springen.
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
            // Schnelleres Bild nach dem Umschalten bei Sendern ohne regelmäßige IDR-Frames.
            .setTsExtractorFlags(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
        val dataSource = mixedFactory
        val mediaSources = DefaultMediaSourceFactory(context, extractors)
            .setDataSourceFactory(dataSource)
            // Kurze Aussetzer innerhalb von ExoPlayer selbst überbrücken.
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(6))

        return ExoPlayer.Builder(context, renderers)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setMediaSourceFactory(mediaSources)
            .build()
            .also { p ->
                p.addListener(listener)
                p.addAnalyticsListener(analytics)
            }
    }

    private val analytics = object : AnalyticsListener {
        override fun onDroppedVideoFrames(eventTime: AnalyticsListener.EventTime, droppedFrames: Int, elapsedMs: Long) {
            this@PlayerEngine.droppedFrames += droppedFrames
        }
        // Wie der Ton ausgegeben wird: Dolby/DTS unverändert an Soundbar/AVR (Passthrough,
        // wenn HDMI-Gerät und System es melden) oder dekodiert als PCM (Mehrkanal bzw. Stereo).
        override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, config: AudioSink.AudioTrackConfig) {
            audioOutput = audioOutputLabel(config.encoding, Integer.bitCount(config.channelConfig))
        }
        override fun onVideoDecoderInitialized(eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long) {
            videoDecoderName = decoderName
        }
    }

    private var bufferPeakMs = 0L
    private var lastDrainReconnectMs = 0L
    private val drainWatch = object : Runnable {
        override fun run() {
            val src = source
            if (released || src == null) return
            handler.postDelayed(this, DRAIN_CHECK_MS)
            if (isVod || src.isHls || forceHls || player.playbackState != Player.STATE_READY || !player.playWhenReady) return
            val buffered = player.totalBufferedDuration
            bufferPeakMs = maxOf(bufferPeakMs, buffered)
            val now = android.os.SystemClock.elapsedRealtime()
            if (bufferPeakMs >= DRAIN_PEAK_MS && buffered < DRAIN_LOW_MS && now - lastDrainReconnectMs >= DRAIN_MIN_INTERVAL_MS) {
                lastDrainReconnectMs = now
                reconnects++
                startSource(keepAttempt = false)
            }
        }
    }

    private val stableRunnable = Runnable { attempt = 0 }
    private val stallRunnable = Runnable { if (!released && source != null) scheduleReconnect("Stream hängt") }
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
                // Live-Streams enden nicht: Ende = Server hat die Verbindung geschlossen.
                Player.STATE_ENDED -> if (isVod) onEnded?.invoke() else scheduleReconnect("Stream beendet")
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            // Ohne Dateiendung kann ein HLS-Stream als TS fehlschlagen: einmal als HLS versuchen.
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

    // Erst hier bauen: Listener und Fabriken oben müssen schon initialisiert sein.
    val player: ExoPlayer = buildPlayer()

    /**
     * WLAN/Netz zurück (z. B. Fire TV nach Router-Neustart): nicht auf die nächste
     * Wartezeit (bis 20 s) oder gar „fehlgeschlagen“ warten, sondern sofort neu verbinden.
     */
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

    /** Spielt eine (vom Rust-Kern geprüfte) Quelle ab. */
    /**
     * Timeshift: lokale HLS-Liste aus dem Rust-Mitschnitt. Startet am Anfang des
     * Puffers (= Moment der Pause); spulen geht im ganzen Puffer.
     */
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
        attempt = 0
        droppedFrames = 0
        reconnects = 0
        videoDecoderName = null
        startSource(keepAttempt = false)
        // Timeshift: bei Neuverbindung nicht wieder an den Anfang des Puffers springen.
        if (windowStart) resumeAtMs = C.TIME_UNSET
    }

    private fun startSource(keepAttempt: Boolean) {
        val src = source ?: return
        if (released) return
        handler.removeCallbacks(reconnectRunnable)
        handler.removeCallbacks(stallRunnable)
        handler.removeCallbacks(drainWatch)
        bufferPeakMs = 0
        handler.postDelayed(drainWatch, DRAIN_CHECK_MS)
        dataSourceFactory.setUserAgent(src.userAgent ?: USER_AGENT)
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
        // Film: nach dem Neuverbinden an derselben Stelle weiter.
        if (isVod && player.currentPosition > 0) resumeAtMs = player.currentPosition
        val delay = RECONNECT_DELAYS_MS[attempt]
        attempt++
        reconnects++
        onState(EngineState(EngineStatus.RECONNECTING, attempt, reason))
        handler.postDelayed(reconnectRunnable, delay)
    }

    /** Hält die Wiedergabe an und trennt die Verbindung (z. B. App im Hintergrund). */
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
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    companion object {
        const val USER_AGENT = "IPTVPlayer/0.3"
        private const val BLOCKED_REDIRECT = "Unsichere Weiterleitung blockiert"
        private const val BLOCKED_TARGET = "Ziel-Adresse ist nicht erlaubt"

        /** Fehlertext ohne URL (die enthält Zugangsdaten). */
        fun describe(e: PlaybackException): String {
            val cause = e.cause
            return when {
                cause is HttpDataSource.InvalidResponseCodeException -> when (cause.responseCode) {
                    401, 403 -> "Zugriff verweigert (HTTP ${cause.responseCode}) – evtl. maximale Verbindungen erreicht"
                    404 -> "Sender nicht gefunden (HTTP 404)"
                    else -> "Server-Fehler (HTTP ${cause.responseCode})"
                }
                e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED -> "Keine Verbindung zum Server"
                e.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "Zeitüberschreitung der Verbindung"
                e.errorCode in 3000..3999 -> "Stream-Format wird nicht unterstützt oder ist beschädigt"
                e.errorCode in 4000..4999 -> "Decoder-Fehler – im Menü auf Software-Decoder umschalten"
                generateSequence(e as Throwable) { it.cause }.any { it.message == BLOCKED_REDIRECT } -> BLOCKED_REDIRECT
                generateSequence(e as Throwable) { it.cause }.any { it.message == BLOCKED_TARGET } -> BLOCKED_TARGET
                else -> "Wiedergabefehler (${e.errorCodeName})"
            }
        }
    }
}

/** Beschriftung der Tonausgabe für Info-Leiste, Menü und Statistik. */
internal fun audioOutputLabel(encoding: Int, channels: Int): String = when (encoding) {
    C.ENCODING_AC3 -> "Dolby Digital → HDMI"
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
        else -> "PCM $channels Kanäle"
    }
}

/**
 * Wählt je Adresse: `file://` innerhalb von [allowedDir] per Datei, alles andere über
 * das Netz (dort prüft der Interceptor). Andere Dateien werden abgelehnt.
 */
@OptIn(UnstableApi::class)
private class LocalOrNetworkDataSource(private val network: DataSource, private val allowedDir: java.io.File) : DataSource {
    private val file = FileDataSource()
    private var current: DataSource? = null

    override fun addTransferListener(transferListener: TransferListener) {
        network.addTransferListener(transferListener)
        file.addTransferListener(transferListener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val uri = dataSpec.uri
        val target = if (uri.scheme == "file") {
            val path = java.io.File(uri.path ?: "").canonicalFile
            val dir = allowedDir.canonicalFile
            if (!path.path.startsWith(dir.path + java.io.File.separator)) throw IOException("Lokale Datei nicht erlaubt")
            file
        } else {
            network
        }
        current = target
        return target.open(dataSpec)
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int = current?.read(buffer, offset, length) ?: C.RESULT_END_OF_INPUT

    override fun getUri(): android.net.Uri? = current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = current?.responseHeaders ?: emptyMap()

    override fun close() {
        current?.close()
        current = null
    }
}
