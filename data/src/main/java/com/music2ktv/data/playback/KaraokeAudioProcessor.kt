@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import com.music2ktv.engine.dsp.SpectrumAnalyzer
import com.music2ktv.engine.dsp.VocalCutDsp
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 音频线程独占 DSP 状态；UI 仅切换 volatile 开关。缓冲区复用，不为每个采样点分配对象。 */
class KaraokeAudioProcessor : BaseAudioProcessor() {
    @Volatile
    var vocalCut = false
    private val _levels = MutableStateFlow(List(32) { 0f })
    val levels = _levels.asStateFlow()
    private var dsp: VocalCutDsp? = null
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
            dsp = VocalCutDsp(inputAudioFormat.sampleRate)
            analyzer = SpectrumAnalyzer(inputAudioFormat.sampleRate)
        }
        _levels.value = List(32) { 0f }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val encoding = inputAudioFormat.encoding
        val bytesPerSample = if (encoding == C.ENCODING_PCM_FLOAT) 4 else 2
        val count = inputBuffer.remaining() / bytesPerSample
        if (samples.size < count) samples = FloatArray(count)
        inputBuffer.order(ByteOrder.nativeOrder())
        for (i in 0 until count) samples[i] = if (bytesPerSample == 4) inputBuffer.float else inputBuffer.short / 32768f
        dsp?.let {
            it.enabled = vocalCut
            it.process(samples, count / inputAudioFormat.channelCount, inputAudioFormat.channelCount)
        }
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
        dsp = null
        analyzer = null
        samples = FloatArray(0)
        _levels.value = List(32) { 0f }
    }
}
