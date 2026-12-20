package com.music2ktv.engine.tags

/** 标签解析使用的无符号及大端整数读取工具。 */
internal object BinaryRead {
    fun byte(value: Byte): Int = value.toInt() and 0xff

    fun be24(
        bytes: ByteArray,
        offset: Int,
    ): Int = (byte(bytes[offset]) shl 16) or (byte(bytes[offset + 1]) shl 8) or byte(bytes[offset + 2])

    fun be32(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        (byte(bytes[offset]) shl 24) or (byte(bytes[offset + 1]) shl 16) or
            (byte(bytes[offset + 2]) shl 8) or byte(bytes[offset + 3])

    fun synchsafe(
        bytes: ByteArray,
        offset: Int,
    ): Int =
        ((byte(bytes[offset]) and 0x7f) shl 21) or
            ((byte(bytes[offset + 1]) and 0x7f) shl 14) or
            ((byte(bytes[offset + 2]) and 0x7f) shl 7) or
            (byte(bytes[offset + 3]) and 0x7f)
}
