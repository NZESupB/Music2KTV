@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import java.nio.ByteBuffer

/** 只给分轨定位移除 renderer 偏移；下游 AudioSink 始终接收 Media3 原始时间戳。 */
internal class VocalAudioSink(
    sink: AudioSink,
    private val processor: KaraokeAudioProcessor,
) : ForwardingAudioSink(sink) {
    override fun setOutputStreamOffsetUs(outputStreamOffsetUs: Long) {
        processor.setOutputStreamOffsetUs(outputStreamOffsetUs)
        super.setOutputStreamOffsetUs(outputStreamOffsetUs)
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        // 重试同一缓冲时 positionInput 已是无操作，不需要额外指纹。
        processor.positionInput(presentationTimeUs)
        return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    override fun flush() {
        super.flush()
        processor.resetPosition()
    }

    override fun handleDiscontinuity() {
        super.handleDiscontinuity()
        processor.resetPosition()
    }
}
