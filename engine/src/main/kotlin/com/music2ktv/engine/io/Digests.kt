package com.music2ktv.engine.io

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** 常用摘要与查表十六进制编码工具。 */
object Digests {
    fun hashHex(
        algorithm: String,
        bytes: ByteArray,
    ): String = MessageDigest.getInstance(algorithm).digest(bytes).toHexString()

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    fun sha256Hex(bytes: ByteArray): String = sha256(bytes).toHexString()

    fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(Charsets.UTF_8))

    fun sha256File(
        file: File,
        onChunk: ((Long) -> Unit)? = null,
    ): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                if (count == 0) continue
                digest.update(buffer, 0, count)
                total += count
                onChunk?.invoke(total)
            }
        }
        return digest.digest().toHexString()
    }
}

private val HEX = "0123456789abcdef".toCharArray()

fun ByteArray.toHexString(): String {
    val result = CharArray(size * 2)
    for (index in indices) {
        val value = this[index].toInt() and 0xff
        result[index * 2] = HEX[value ushr 4]
        result[index * 2 + 1] = HEX[value and 0x0f]
    }
    return String(result)
}
