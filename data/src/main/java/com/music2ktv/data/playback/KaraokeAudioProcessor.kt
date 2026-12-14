@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.music2ktv.data.vocal.VocalSeparationWorker
import com.music2ktv.data.vocal.VocalStemSource
import com.music2ktv.engine.dsp.SpectrumAnalyzer
import com.music2ktv.engine.vocal.VocalMixer
import com.music2ktv.engine.vocal.VocalStemWindow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 音频线程独占 DSP 状态；UI 仅切换 volatile 开关。缓冲区复用，不为每个采样点分配对象。 */
class KaraokeAudioProcessor : BaseAudioProcessor() {
    @Volatile
    var vocalCut = false

    @Volatile
    var vocalStrength = 1f
    internal var separation: VocalStemSource? = null
    private var outputStreamOffsetUs = 0L
    private var inputPositionUs = 0L
    private var processedFrames = 0L
    private var needsPosition = true

    @Volatile
    var accompanimentActive = false
        private set
    private var mix = 0f
    private var fadingTail: VocalStemWindow? = null
    private val _levels = MutableStateFlow(List(32) { 0f })
    val levels = _levels.asStateFlow()
    private var analyzer: SpectrumAnalyzer? = null
    private var samples = FloatArray(0)
    private var lastPublishNs = 0L

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding !in intArrayOf(C.ENCODING_PCM_16BIT, C.ENCODING_PCM_FLOAT)) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        if (inputAudioFormat.sampleRate > 0) {
            analyzer = SpectrumAnalyzer(inputAudioFormat.sampleRate)
        }
        mix = 0f
        fadingTail = null
        if (processedFrames != 0L) needsPosition = true
        processedFrames = 0L
        accompanimentActive = false
        _levels.value = List(32) { 0f }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        needsPosition = false
        val encoding = inputAudioFormat.encoding
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val count = inputBuffer.remaining() / bytesPerSample
        if (samples.size < count) samples = FloatArray(count)
        inputBuffer.order(ByteOrder.nativeOrder())
        for (i in 0 until count) samples[i] = if (bytesPerSample == 4) inputBuffer.float else inputBuffer.short / 32768f
        val worker = separation
        val snapshot = worker?.window
        val channels = inputAudioFormat.channelCount
        val sampleRate = inputAudioFormat.sampleRate
        val frames = count / channels
        val step = 1f / (sampleRate * 0.03f)
        var ready = false
        for (frame in 0 until frames) {
            val modelPosition =
                (
                    inputPositionUs / 1_000_000.0 +
                        (processedFrames + frame).toDouble() / sampleRate
                ) * VocalSeparationWorker.SAMPLE_RATE
            val at = modelPosition.coerceAtLeast(0.0)
            val window = fadingTail ?: snapshot
            val left =
                if ((vocalCut || mix > 0f) &&
                    channels in 1..2 &&
                    worker != null &&
                    window != null
                ) {
                    window.sample(at, 0, worker.planner)
                } else {
                    Float.NaN
                }
            val right = if (left.isFinite() && worker != null && window != null) window.sample(at, 1, worker.planner) else Float.NaN
            ready = left.isFinite() && right.isFinite()
            val tailOnly = ready && worker != null && window != null && window.missingNext(at, worker.planner)
            val target = if (ready && !tailOnly && vocalCut) vocalStrength else 0f
            mix = if (ready) mix + (target - mix).coerceIn(-step, step) else 0f
            fadingTail = if (tailOnly && mix > 0f) window else null
            if (ready) {
                repeat(channels) { channel ->
                    val instrumental =
                        if (channels == 1) {
                            (left + right) * 0.5f
                        } else if (channel == 0) {
                            left
                        } else {
                            right
                        }
                    val index = frame * channels + channel
                    samples[index] = VocalMixer.sample(samples[index], instrumental, mix)
                }
            }
        }
        processedFrames += frames
        accompanimentActive = vocalCut && ready && mix > 0f
        val updated = analyzer?.feed(samples, count / inputAudioFormat.channelCount, inputAudioFormat.channelCount) == true
        val now = System.nanoTime()
        if (updated && now - lastPublishNs >= 33_000_000L) {
            lastPublishNs = now
            _levels.value = analyzer!!.levels().toList()
        }
        val output = replaceOutputBuffer(count * bytesPerSample).order(ByteOrder.nativeOrder())
        for (i in 0 until count) {
            if (bytesPerSample == 4) {
                output.putFloat(samples[i].coerceIn(-1f, 1f))
            } else {
                output.putShort((samples[i] * 32768f).toInt().coerceIn(-32768, 32767).toShort())
            }
        }
        output.flip()
    }

    override fun onReset() {
        outputStreamOffsetUs = 0L
        inputPositionUs = 0L
        processedFrames = 0L
        needsPosition = true
        analyzer = null
        samples = FloatArray(0)
        _levels.value = List(32) { 0f }
        mix = 0f
        fadingTail = null
        accompanimentActive = false
    }

    /** AudioSink 在每个解码缓冲首次进入时传入真实 PTS，seek/flush 后不靠 UI 时钟推算采样位置。 */
    internal fun positionInput(presentationTimeUs: Long) {
        if (!needsPosition) return
        inputPositionUs = (presentationTimeUs - outputStreamOffsetUs).coerceAtLeast(0)
        processedFrames = 0L
        needsPosition = false
    }

    internal fun setOutputStreamOffsetUs(offsetUs: Long) {
        outputStreamOffsetUs = offsetUs
        resetPosition()
    }

    internal fun resetPosition() {
        needsPosition = true
        accompanimentActive = false
        mix = 0f
        fadingTail = null
    }
}
