package com.music2ktv.engine.vocal

import java.io.IOException
import java.nio.ByteBuffer

class Mp3PacketWindow {
    private val tail = arrayOfNulls<ByteArray>(96)
    private var first = 0L
    private var next = 0L
    private var cursor = 0L

    fun canResume(target: Long): Boolean = target >= first

    fun reset() {
        tail.fill(null)
        first = 0L
        next = 0L
        cursor = 0L
    }

    fun position(
        target: Long,
        advance: () -> Boolean,
    ) {
        require(canResume(target))
        while (next < target) {
            if (!advance()) throw IOException("MP3 音频早于目标分块结束")
            next++
            first = next
        }
        cursor = target
    }

    fun hasBufferedPacket(): Boolean = cursor < next

    fun replay(input: ByteBuffer): Int {
        check(hasBufferedPacket())
        val packet = checkNotNull(tail[(cursor % tail.size).toInt()])
        input.put(packet)
        cursor++
        return packet.size
    }

    fun record(
        input: ByteBuffer,
        size: Int,
    ) {
        check(cursor == next)
        require(size in 1..4096) { "MP3 压缩帧长度异常" }
        val packet = ByteArray(size)
        input.duplicate().apply { position(0) }.get(packet)
        tail[(next % tail.size).toInt()] = packet
        next++
        cursor = next
        first = maxOf(first, next - tail.size)
    }
}
