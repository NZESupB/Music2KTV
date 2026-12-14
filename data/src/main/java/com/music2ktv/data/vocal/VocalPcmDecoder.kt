@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.vocal

import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.media3.common.C
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.music2ktv.engine.vocal.Mp3FrameClock
import com.music2ktv.engine.vocal.Mp3PacketWindow
import java.io.Closeable
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

/** 一段有限时间窗的双声道 PCM；单声道输入复制到左右，采样率保持解码器原值。 */
data class DecodedPcm(
    val sampleRate: Int,
    val left: FloatArray,
    val right: FloatArray,
    val endOfStream: Boolean = false,
)

/**
 * 分离任务专用解码器。工厂由播放层提供，远程曲目只能传入 PlaybackCache 的只读工厂。
 * 所有 Media3 open/read/close 均由本次解码生命周期完成；取消方只使 isCancelled 返回 true。
 */
object VocalPcmDecoder {
    private const val MAX_WINDOW_US = 15_000_000L
    private const val CODEC_TIMEOUT_US = 10_000L
    private const val MAX_IDLE_POLLS = 1_000

    /** 解码器块边界允许丢弃的最大采样数（约 93ms），超过即视为真实时间轴断裂。 */
    private const val MAX_CODEC_GAP_FRAMES = 4_096
    private const val MAX_SAMPLE_RATE = 192_000

    fun decode(
        factory: DataSource.Factory,
        uri: String,
        startUs: Long,
        endUs: Long,
        isCancelled: () -> Boolean = { false },
    ): DecodedPcm = Session(factory, uri, isCancelled).use { it.decode(startUs, endUs) }

    internal class Session(
        private val factory: DataSource.Factory,
        private val uri: String,
        private val isCancelled: () -> Boolean,
    ) : Closeable {
        private var source: ExtractorSource? = null
        private var opened: MediaExtractor? = null
        private var track = -1
        private val packets = Mp3PacketWindow()

        private fun open(): MediaExtractor {
            close()
            val input = ExtractorSource(factory, uri, isCancelled)
            source = input
            val extractor = MediaExtractor()
            opened = extractor
            extractor.setDataSource(input)
            track =
                (0 until extractor.trackCount).firstOrNull {
                    extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
                } ?: throw IOException("歌曲没有可解码的音轨")
            extractor.selectTrack(track)
            return extractor
        }

        fun decode(
            startUs: Long,
            endUs: Long,
        ): DecodedPcm {
            require(startUs >= 0L && endUs > startUs && endUs - startUs <= MAX_WINDOW_US) {
                "消人声解码窗口必须在 0 到 15 秒内"
            }
            checkCancelled(isCancelled)
            try {
                return decodeTrack(startUs, endUs)
            } finally {
                source?.releaseInput()
            }
        }

        private fun decodeTrack(
            startUs: Long,
            endUs: Long,
        ): DecodedPcm {
            var extractor = opened ?: open()
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: throw IOException("歌曲缺少音频格式")
            val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            validateFormat(sampleRate, format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            // 与播放端的 gapless 裁剪一致：编码器延迟不属于歌曲时间轴。
            val delayFrames = format.intOr(MediaFormat.KEY_ENCODER_DELAY, 0).coerceAtLeast(0)
            val paddingFrames = format.intOr(MediaFormat.KEY_ENCODER_PADDING, 0).coerceAtLeast(0)
            // 延迟和尾填充由下方统一处理，避免平台解码器再次裁剪造成双重偏移。
            format.setInteger(MediaFormat.KEY_ENCODER_DELAY, 0)
            format.setInteger(MediaFormat.KEY_ENCODER_PADDING, 0)
            val delayUs = delayFrames * 1_000_000L / sampleRate
            val prerollUs = (startUs + delayUs - 200_000L).coerceAtLeast(0L)
            val clock =
                if (mime == MediaFormat.MIMETYPE_AUDIO_MPEG) {
                    Mp3FrameClock(sampleRate, prerollUs).also { clock ->
                        if (!packets.canResume(clock.skipPackets)) {
                            extractor = open()
                            packets.reset()
                        }
                        packets.position(clock.skipPackets) {
                            checkCancelled(isCancelled)
                            extractor.advance()
                        }
                    }
                } else {
                    extractor.seekTo(prerollUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    null
                }
            val codec = MediaCodec.createDecoderByType(mime)
            var started = false
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                started = true
                return decodeWindow(codec, extractor, sampleRate, delayFrames, paddingFrames, startUs, endUs, clock, packets, isCancelled)
            } finally {
                try {
                    if (started) codec.stop()
                } finally {
                    codec.release()
                }
            }
        }

        override fun close() {
            try {
                opened?.release()
            } finally {
                opened = null
                source?.close()
                source = null
                packets.reset()
            }
        }
    }

    private fun decodeWindow(
        codec: MediaCodec,
        extractor: MediaExtractor,
        initialSampleRate: Int,
        delayFrames: Int,
        paddingFrames: Int,
        startUs: Long,
        endUs: Long,
        clock: Mp3FrameClock?,
        packets: Mp3PacketWindow,
        isCancelled: () -> Boolean,
    ): DecodedPcm {
        var sampleRate = initialSampleRate
        var channels = 0
        var encoding = C.ENCODING_PCM_16BIT
        var left: FloatArray? = null
        var right: FloatArray? = null
        var startFrame = 0L
        var copiedEnd = 0
        var inputEnded = false
        var idlePolls = 0
        val info = MediaCodec.BufferInfo()
        while (true) {
            checkCancelled(isCancelled)
            var progressed = false
            if (!inputEnded) {
                val inputIndex = codec.dequeueInputBuffer(CODEC_TIMEOUT_US)
                if (inputIndex >= 0) {
                    val input = codec.getInputBuffer(inputIndex) ?: throw IOException("音频解码器未提供输入缓冲")
                    input.clear()
                    val replay = clock != null && packets.hasBufferedPacket()
                    val size = if (replay) packets.replay(input) else extractor.readSampleData(input, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        if (!replay && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
                            throw IOException("消人声不支持加密音轨")
                        }
                        if (clock != null && !replay) packets.record(input, size)
                        codec.queueInputBuffer(inputIndex, 0, size, clock?.nextTimeUs() ?: extractor.sampleTime, 0)
                        if (!replay) extractor.advance()
                    }
                    progressed = true
                }
            }
            when (val outputIndex = codec.dequeueOutputBuffer(info, CODEC_TIMEOUT_US)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = codec.outputFormat
                    val newRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    validateFormat(newRate, channels)
                    if (left != null && sampleRate != newRate) throw IOException("歌曲在解码中改变了采样率")
                    if (newRate != initialSampleRate && delayFrames != 0) {
                        throw IOException("解码器改变了含编码延迟音轨的采样率，无法对齐分轨")
                    }
                    sampleRate = newRate
                    encoding = format.intOr(MediaFormat.KEY_PCM_ENCODING, C.ENCODING_PCM_16BIT)
                    bytesPerSample(encoding)
                    startFrame = startUs * sampleRate / 1_000_000L
                    val frameCount = (endUs * sampleRate / 1_000_000L - startFrame).toInt()
                    if (left == null) {
                        left = FloatArray(frameCount)
                        right = FloatArray(frameCount)
                    }
                    progressed = true
                }
                MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                else -> {
                    if (outputIndex < 0) continue
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val output = codec.getOutputBuffer(outputIndex) ?: throw IOException("音频解码器未提供输出缓冲")
                            val l = left ?: throw IOException("音频解码器未报告 PCM 格式")
                            val r = right ?: throw IOException("音频解码器未报告 PCM 格式")
                            output.order(ByteOrder.nativeOrder())
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            val frameBytes = bytesPerSample(encoding) * channels
                            if (info.size % frameBytes != 0) throw IOException("解码 PCM 未按采样帧对齐")
                            val frames = info.size / frameBytes
                            val sourceStart = (info.presentationTimeUs.toDouble() * sampleRate / 1_000_000.0).roundToLong() - delayFrames
                            val from = (startFrame - sourceStart).coerceIn(0L, frames.toLong()).toInt()
                            val until = (startFrame + l.size - sourceStart).coerceIn(0L, frames.toLong()).toInt()
                            if (until > from) {
                                val destination = (sourceStart + from - startFrame).toInt()
                                // 解码器在块边界可能丢弃不足一帧的采样，留空可保持绝对时间轴对齐；
                                // 超过容差就是真实错位，仍必须显式失败。
                                val gap = destination - copiedEnd
                                if (gap > MAX_CODEC_GAP_FRAMES) {
                                    throw IOException("音频解码时间轴不连续（缺 $gap 帧），无法对齐分轨")
                                }
                                output.position(info.offset + from * frameBytes)
                                for (frame in from until until) {
                                    val index = destination + frame - from
                                    val value = readSample(output, encoding)
                                    l[index] = value
                                    r[index] = if (channels == 1) value else readSample(output, encoding)
                                }
                                copiedEnd = maxOf(copiedEnd, destination + until - from)
                            }
                            if (copiedEnd == l.size && info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) {
                                return DecodedPcm(sampleRate, l, r)
                            }
                        }
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            val l = left ?: throw IOException("歌曲没有可解码的 PCM 数据")
                            val r = right ?: throw IOException("歌曲没有可解码的 PCM 数据")
                            val validEnd = (copiedEnd - paddingFrames).coerceAtLeast(0)
                            if (validEnd == 0) throw IOException("分块没有有效的音频采样")
                            return DecodedPcm(sampleRate, l.copyOf(validEnd), r.copyOf(validEnd), endOfStream = true)
                        }
                    } finally {
                        codec.releaseOutputBuffer(outputIndex, false)
                    }
                    progressed = true
                }
            }
            idlePolls = if (progressed) 0 else idlePolls + 1
            if (idlePolls >= MAX_IDLE_POLLS) throw IOException("音频解码器长时间无响应")
        }
    }

    private fun validateFormat(
        sampleRate: Int,
        channels: Int,
    ) {
        if (sampleRate !in 8_000..MAX_SAMPLE_RATE) throw IOException("不支持的音频采样率：$sampleRate")
        if (channels !in 1..2) throw IOException("消人声只支持单声道或立体声音轨")
    }

    private fun bytesPerSample(encoding: Int): Int =
        when (encoding) {
            C.ENCODING_PCM_8BIT -> 1
            C.ENCODING_PCM_16BIT -> 2
            C.ENCODING_PCM_24BIT -> 3
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> 4
            else -> throw IOException("不支持的 PCM 编码：$encoding")
        }

    private fun readSample(
        buffer: ByteBuffer,
        encoding: Int,
    ): Float {
        val value =
            when (encoding) {
                C.ENCODING_PCM_8BIT -> ((buffer.get().toInt() and 0xff) - 128) / 128f
                C.ENCODING_PCM_16BIT -> buffer.short / 32768f
                C.ENCODING_PCM_24BIT -> {
                    val bits = (buffer.get().toInt() and 0xff) or ((buffer.get().toInt() and 0xff) shl 8) or (buffer.get().toInt() shl 16)
                    bits / 8388608f
                }
                C.ENCODING_PCM_32BIT -> (buffer.int / 2147483648.0).toFloat()
                C.ENCODING_PCM_FLOAT -> buffer.float
                else -> throw IOException("不支持的 PCM 编码：$encoding")
            }
        if (!value.isFinite()) throw IOException("音频解码器输出了非有限采样值")
        return value
    }

    private fun MediaFormat.intOr(
        key: String,
        default: Int,
    ): Int = if (containsKey(key)) getInteger(key) else default

    private fun checkCancelled(isCancelled: () -> Boolean) {
        if (isCancelled() || Thread.currentThread().isInterrupted) throw InterruptedIOException("消人声解码已取消")
    }

    /** MediaExtractor 的随机读取适配；顺序读复用响应，只有真实跳读才重新 open。 */
    internal class ExtractorSource(
        private val factory: DataSource.Factory,
        private val uri: String,
        private val isCancelled: () -> Boolean,
    ) : MediaDataSource() {
        private var source: DataSource? = null
        private var position = 0L
        private var size = C.LENGTH_UNSET.toLong()
        private var closed = false

        @Synchronized
        override fun getSize(): Long {
            checkCancelled(isCancelled)
            ensureOpen(0L, forcePosition = false)
            return size
        }

        @Synchronized
        override fun readAt(
            position: Long,
            buffer: ByteArray,
            offset: Int,
            size: Int,
        ): Int {
            checkCancelled(isCancelled)
            if (position < 0L) throw IOException("音轨读取位置不可为负数")
            if (size == 0) return 0
            ensureOpen(position)
            val count = source!!.read(buffer, offset, size)
            checkCancelled(isCancelled)
            if (count == 0) throw IOException("音轨读取没有取得进展")
            if (count < 0 && position < this.size) throw IOException("音轨数据早于声明长度结束")
            if (count > 0) this.position += count
            return count
        }

        private fun ensureOpen(
            at: Long,
            forcePosition: Boolean = true,
        ) {
            if (closed) throw IOException("音轨数据源已关闭")
            if (source != null && (!forcePosition || position == at)) return
            source?.close()
            source = null
            val opened = factory.createDataSource()
            try {
                val remaining =
                    opened.open(
                        DataSpec
                            .Builder()
                            .setUri(uri)
                            .setPosition(at)
                            .build(),
                    )
                source = opened
                position = at
                if (remaining != C.LENGTH_UNSET.toLong()) size = at + remaining
            } catch (e: Exception) {
                try {
                    opened.close()
                } catch (closeFailure: Exception) {
                    e.addSuppressed(closeFailure)
                }
                throw e
            }
        }

        @Synchronized
        override fun close() {
            if (closed) return
            closed = true
            releaseInput()
        }

        @Synchronized
        fun releaseInput() {
            val opened = source
            source = null
            opened?.close()
        }
    }
}
