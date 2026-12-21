package com.music2ktv.data.core

import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.Response
import okhttp3.ResponseBody
import okio.ForwardingSource
import okio.buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

fun java.io.InputStream.readBytesLimited(
    maxBytes: Int,
    message: String = "响应超过大小限制",
    onStep: () -> Unit = {},
): ByteArray {
    require(maxBytes > 0) { "maxBytes must be positive" }
    val output = ByteArrayOutputStream(minOf(maxBytes, 8192))
    val buffer = ByteArray(8192)
    while (true) {
        onStep()
        val count = read(buffer)
        onStep()
        if (count < 0) return output.toByteArray()
        if (output.size() > maxBytes - count) throw IOException(message)
        output.write(buffer, 0, count)
    }
}

fun commitAtomically(
    staging: File,
    target: File,
    failureMessage: String,
) {
    if (!staging.exists()) throw IOException("临时文件不存在：${staging.name}")
    if (!staging.renameTo(target)) throw IOException(failureMessage)
}

fun executeCancellable(
    call: Call,
    attach: (Call) -> Unit = {},
    detach: (Call) -> Unit = {},
    isCancelled: () -> Boolean = { false },
): Response {
    attach(call)
    try {
        if (isCancelled()) throw CancellationException("请求已取消")
        val response = call.execute()
        val body = response.body
        val source =
            object : ForwardingSource(body.source()) {
                override fun close() {
                    try {
                        super.close()
                    } finally {
                        detach(call)
                    }
                }
            }.buffer()
        return response
            .newBuilder()
            .body(
                object : ResponseBody() {
                    override fun contentType() = body.contentType()

                    override fun contentLength() = body.contentLength()

                    override fun source() = source
                },
            ).build()
    } catch (error: Throwable) {
        detach(call)
        if (error is IOException && isCancelled()) throw CancellationException("请求已取消", error)
        throw error
    }
}
