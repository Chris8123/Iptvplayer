package de.iptvplayer.app.player

import android.content.Context
import android.os.Handler
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.CryptoConfig
import androidx.media3.decoder.DecoderException
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.decoder.SimpleDecoder
import androidx.media3.decoder.SimpleDecoderOutputBuffer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DecoderAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import de.iptvplayer.core.Mp2Decoder

private const val BUFFER_COUNT = 4
private const val INPUT_SIZE = 8192
private const val DEFAULT_RATE = 48_000
private const val DEFAULT_CHANNELS = 2

@UnstableApi
open class Mp2RenderersFactory(context: Context) : DefaultRenderersFactory(context) {
    override fun buildAudioRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        audioSink: AudioSink,
        eventHandler: Handler,
        eventListener: AudioRendererEventListener,
        out: ArrayList<Renderer>,
    ) {
        super.buildAudioRenderers(context, extensionRendererMode, mediaCodecSelector, enableDecoderFallback, audioSink, eventHandler, eventListener, out)
        out.add(Mp2AudioRenderer(eventHandler, eventListener, audioSink))
    }
}

@UnstableApi
private class Mp2AudioRenderer(
    handler: Handler,
    listener: AudioRendererEventListener,
    sink: AudioSink,
) : DecoderAudioRenderer<Mp2SoftwareDecoder>(handler, listener, sink) {

    override fun getName(): String = "Mp2AudioRenderer"

    override fun supportsFormatInternal(format: Format): Int {
        if (format.sampleMimeType != MimeTypes.AUDIO_MPEG_L2) return C.FORMAT_UNSUPPORTED_TYPE
        val pcm = pcmFormat(format.sampleRate.takeIf { it > 0 } ?: DEFAULT_RATE, format.channelCount.takeIf { it > 0 } ?: DEFAULT_CHANNELS)
        return if (sinkSupportsFormat(pcm)) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE
    }

    override fun createDecoder(format: Format, cryptoConfig: CryptoConfig?): Mp2SoftwareDecoder =
        Mp2SoftwareDecoder(format.sampleRate.takeIf { it > 0 } ?: DEFAULT_RATE, format.channelCount.takeIf { it > 0 } ?: DEFAULT_CHANNELS)

    override fun getOutputFormat(decoder: Mp2SoftwareDecoder): Format = pcmFormat(decoder.sampleRate, decoder.channelCount)
}

private fun pcmFormat(rate: Int, channels: Int): Format =
    Format.Builder()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_16BIT)
        .setSampleRate(rate)
        .setChannelCount(channels)
        .build()

@UnstableApi
private class Mp2SoftwareDecoder(
    @Volatile var sampleRate: Int,
    @Volatile var channelCount: Int,
) : SimpleDecoder<DecoderInputBuffer, SimpleDecoderOutputBuffer, DecoderException>(
    Array(BUFFER_COUNT) { DecoderInputBuffer.newNoDataInstance() },
    Array(BUFFER_COUNT) { SimpleDecoderOutputBuffer { } },
) {
    private val core = Mp2Decoder()

    init {
        setInitialInputBufferSize(INPUT_SIZE)
    }

    override fun getName(): String = "Mp2SoftwareDecoder"

    override fun createInputBuffer(): DecoderInputBuffer = DecoderInputBuffer(DecoderInputBuffer.BUFFER_REPLACEMENT_MODE_NORMAL)

    override fun createOutputBuffer(): SimpleDecoderOutputBuffer = SimpleDecoderOutputBuffer { releaseOutputBuffer(it) }

    override fun createUnexpectedDecodeException(error: Throwable): DecoderException = DecoderException("MP2 decode failed", error)

    override fun decode(input: DecoderInputBuffer, output: SimpleDecoderOutputBuffer, reset: Boolean): DecoderException? {
        if (reset) core.reset()
        val data = input.data ?: return null
        val bytes = ByteArray(data.remaining())
        data.get(bytes)
        val frame = core.decode(bytes)
        if (frame == null) {
            output.shouldBeSkipped = true
            return null
        }
        sampleRate = frame.sampleRate.toInt()
        channelCount = frame.channels.toInt()
        val target = output.init(input.timeUs, frame.pcm.size)
        target.put(frame.pcm)
        target.flip()
        return null
    }

    override fun release() {
        super.release()
        core.close()
    }
}
