package com.legitimateapps.dulcet.core

import android.content.Context
import android.os.Handler
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.Timeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioRendererEventListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.MediaSource
import java.nio.ByteBuffer
import kotlin.math.pow
import kotlin.math.roundToInt

/** Spec §12.14: ReplayGain reference is -18 LUFS; target -16 LUFS, attenuating only (-20..0 dB), capped at 1/peak. */
public object SoundCheck {
    public const val PREFERENCES_NAME: String = "dulcet.sound-check"
    public const val ENABLED_KEY: String = "enabled"

    public fun gain(enabled: Boolean, trackGainDb: Double?, trackPeak: Double?, isAtmos: Boolean = false): Float? {
        if (!enabled || isAtmos || trackGainDb == null || trackGainDb !in -40.0..40.0) return null
        val target = 10.0.pow((trackGainDb + 2.0).coerceIn(-20.0, 0.0) / 20.0)
        return if (trackPeak != null && trackPeak > 1.0 && trackPeak <= 10.0) minOf(target, 1.0 / trackPeak).toFloat()
        else target.toFloat()
    }
}

/**
 * Scales decoded PCM samples before AudioTrack so a gapless item boundary switches gain on the
 * incoming song's first sample instead of on AudioTrack's output clock.
 */
@OptIn(UnstableApi::class)
internal class SoundCheckAudioProcessor : BaseAudioProcessor() {
    @Volatile private var gain = 1f

    internal fun setGain(value: Float) {
        gain = if (value.isFinite() && value in 0.1f..1f) value else 1f
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat =
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT, C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> inputAudioFormat
            else -> AudioProcessor.AudioFormat.NOT_SET
        }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val count = inputBuffer.remaining()
        if (count == 0) return
        val g = gain
        val out = replaceOutputBuffer(count)
        if (g >= 1f) { out.put(inputBuffer); out.flip(); return }
        val limit = inputBuffer.limit()
        var pos = inputBuffer.position()
        when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT -> while (pos + 1 < limit) { out.putShort((inputBuffer.getShort(pos) * g).roundToInt().toShort()); pos += 2 }
            C.ENCODING_PCM_FLOAT -> while (pos + 3 < limit) { out.putFloat(inputBuffer.getFloat(pos) * g); pos += 4 }
            C.ENCODING_PCM_24BIT -> while (pos + 2 < limit) {
                val sample = (inputBuffer.get(pos + 2).toInt() shl 16) or ((inputBuffer.get(pos + 1).toInt() and 0xFF) shl 8) or (inputBuffer.get(pos).toInt() and 0xFF)
                val scaled = (sample * g.toDouble()).roundToInt()
                out.put(scaled.toByte()).put((scaled shr 8).toByte()).put((scaled shr 16).toByte())
                pos += 3
            }
            C.ENCODING_PCM_32BIT -> while (pos + 3 < limit) { out.putInt((inputBuffer.getInt(pos) * g.toDouble()).roundToInt()); pos += 4 }
        }
        inputBuffer.position(limit)
        out.flip()
    }
}

@OptIn(UnstableApi::class)
internal class SoundCheckRenderersFactory(
    context: Context,
    private val gainForMediaId: (String) -> Float,
) : DefaultRenderersFactory(context) {
    private val processor = SoundCheckAudioProcessor()

    override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioOutputPlaybackParameters: Boolean): AudioSink =
        DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioOutputPlaybackParameters(enableAudioOutputPlaybackParameters)
            .setAudioProcessors(arrayOf(processor))
            .build()

    override fun buildAudioRenderers(
        context: Context, extensionRendererMode: Int, mediaCodecSelector: MediaCodecSelector, enableDecoderFallback: Boolean,
        audioSink: AudioSink, eventHandler: Handler, eventListener: AudioRendererEventListener, out: ArrayList<Renderer>,
    ) {
        out.add(SoundCheckAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback,
            eventHandler, eventListener, audioSink, processor, gainForMediaId))
    }
}

@OptIn(UnstableApi::class)
private class SoundCheckAudioRenderer(
    context: Context, codecAdapterFactory: MediaCodecAdapter.Factory, mediaCodecSelector: MediaCodecSelector,
    enableDecoderFallback: Boolean, eventHandler: Handler, eventListener: AudioRendererEventListener,
    audioSink: AudioSink, private val processor: SoundCheckAudioProcessor, private val gainForMediaId: (String) -> Float,
) : MediaCodecAudioRenderer(context, codecAdapterFactory, mediaCodecSelector, enableDecoderFallback, eventHandler, eventListener, audioSink) {
    private val period = Timeline.Period()
    private val window = Timeline.Window()
    private val streamGains = LinkedHashMap<Long, Float>()

    override fun onStreamChanged(formats: Array<Format>, startPositionUs: Long, offsetUs: Long, mediaPeriodId: MediaSource.MediaPeriodId) {
        super.onStreamChanged(formats, startPositionUs, offsetUs, mediaPeriodId)
        val atmos = formats.any { it.sampleMimeType == MimeTypes.AUDIO_E_AC3_JOC || it.sampleMimeType == MimeTypes.AUDIO_AC4 }
        val tl = timeline
        val gain = if (atmos || tl.isEmpty) 1f else {
            val index = tl.getIndexOfPeriod(mediaPeriodId.periodUid)
            if (index == C.INDEX_UNSET) 1f
            else gainForMediaId(tl.getWindow(tl.getPeriod(index, period).windowIndex, window).mediaItem.mediaId)
        }
        streamGains[offsetUs] = gain
        while (streamGains.size > 8) streamGains.remove(streamGains.keys.first())
    }

    override fun processOutputBuffer(
        positionUs: Long, elapsedRealtimeUs: Long, codec: MediaCodecAdapter?, buffer: ByteBuffer?, bufferIndex: Int,
        bufferFlags: Int, sampleCount: Int, bufferPresentationTimeUs: Long, isDecodeOnlyBuffer: Boolean,
        isLastBuffer: Boolean, format: Format,
    ): Boolean {
        processor.setGain(streamGains[outputStreamOffsetUs] ?: 1f)
        return super.processOutputBuffer(positionUs, elapsedRealtimeUs, codec, buffer, bufferIndex, bufferFlags,
            sampleCount, bufferPresentationTimeUs, isDecodeOnlyBuffer, isLastBuffer, format)
    }

    override fun onDisabled() { streamGains.clear(); processor.setGain(1f); super.onDisabled() }
    override fun onReset() { streamGains.clear(); processor.setGain(1f); super.onReset() }
}
