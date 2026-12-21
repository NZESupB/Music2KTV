package com.music2ktv.data.source

import com.music2ktv.engine.io.ContentRange
import com.music2ktv.engine.io.RandomAccessSource
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

internal class WebDavRangeStream(
    private val httpClient: OkHttpClient,
    private val url: HttpUrl,
    private val path: String,
    private val size: Long,
    intent: SourceReadIntent,
    metadataMaxBytes: Int,
    private val requestEndExclusive: Long,
    private val onBytesRead: ((Int) -> Unit)?,
) : RandomAccessSource,
    RangeSupportAware {
    /**
     * 顺序播放复用同一个响应。远程 WebDAV 上每个请求都要付一次 RTT，逐块新发 Range 会把吞吐
     * 压到由 RTT 决定的低速；只有读取位置不连续（seek）时才重开响应。
     */
    private var stream: Stream? = null

    @Volatile
    private var released = false

    @Volatile
    override var supportsRange: Boolean? = null
        private set

    /** 当前在途 OkHttp 调用；仅 [cancel]/[close] 从其他线程安全地 cancel，不在此关闭流。 */
    @Volatile
    private var activeCall: Call? = null

    /** 保护 [activeCall] 的发布与取消原子交接：创建后已取消则立即 cancel，不漏新网络操作。 */
    private val callLock = Any()

    /** 元数据短读的单次 Range 上界；0 表示播放的长响应。 */
    private val requestBudget: Int =
        if (intent == SourceReadIntent.METADATA) {
            if (metadataMaxBytes > 0) {
                minOf(metadataMaxBytes, MAX_METADATA_REQUEST_BUDGET)
            } else {
                METADATA_REQUEST_BUDGET
            }
        } else {
            0
        }

    override val length: Long get() = size

    override fun read(
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        FsPaths.checkRead(position, buffer.size, offset, length)
        if (length == 0) return 0
        if (size in 0..position) return -1
        if (released) throw IOException("WebDAV 播放源已关闭：$path")
        var reopens = 0
        while (true) {
            val reused = stream?.let { it.next == position } == true
            // 只有现成的整曲 200 响应可越过首段继续读；不能因此重开越界的 Range。
            if (requestEndExclusive in 0..position && !(reused && supportsRange == false)) return -1
            val active = ensureStream(position) ?: return -1
            val want =
                if (supportsRange == true && requestEndExclusive >= 0) {
                    minOf(length.toLong(), requestEndExclusive - position).toInt()
                } else {
                    length
                }
            val count = readFrom(active, position, buffer, offset, want)
            if (count > 0) return count
            releaseStream()
            if (released) throw IOException("WebDAV 播放源已关闭：$path")
            if (active.limit >= size) {
                // 刚打开的响应即到末尾：文件确实至此结束；复用旧响应时提前结束才是应重试的短读/截断
                if (reused && position < size && reopens++ < MAX_REOPENS) continue
                return -1
            }
            // 元数据有界响应提前结束，且未到文件末尾：同一位置重新请求，继续读取
            if (reopens++ >= MAX_REOPENS) return -1
        }
    }

    private fun readFrom(
        active: Stream,
        position: Long,
        buffer: ByteArray,
        offset: Int,
        length: Int,
    ): Int {
        // 非贪婪流式交付：底层到达任意字节立即向上交付给写盘/解码链路，不等凑满整块 length
        while (true) {
            val count =
                try {
                    active.body.read(buffer, offset, length)
                } catch (error: IOException) {
                    releaseStream()
                    if (released) throw IOException("WebDAV 播放源已关闭：$path", error)
                    throw IOException("WebDAV 读取中断：$path", error)
                }
            if (count < 0) return -1
            if (count > 0) {
                onBytesRead?.invoke(count)
                active.next = position + count
                return count
            }
            // 极少数非阻塞底层流返回 0 时退化单字节 read，防止忙等
            val single =
                try {
                    active.body.read()
                } catch (error: IOException) {
                    releaseStream()
                    if (released) throw IOException("WebDAV 播放源已关闭：$path", error)
                    throw IOException("WebDAV 读取中断：$path", error)
                }
            if (single == -1) return -1
            buffer[offset] = single.toByte()
            onBytesRead?.invoke(1)
            active.next = position + 1
            return 1
        }
    }

    /** 从其他线程安全中断：只 cancel 底层 OkHttp Call，不关闭正在读取的流；由 IO owner 最终 [close]。 */
    override fun cancel() {
        val call =
            synchronized(callLock) {
                released = true
                activeCall.also { activeCall = null }
            }
        runCatching { call?.cancel() }
    }

    override fun close() {
        val call =
            synchronized(callLock) {
                released = true
                activeCall.also { activeCall = null }
            }
        runCatching { call?.cancel() }
        releaseStream()
    }

    private fun ensureStream(position: Long): Stream? {
        stream?.let { current ->
            if (current.next == position) return current
            // 位置不连续（seek）：丢弃旧响应的剩余数据，从新位置重开
            releaseStream()
        }
        if (released) return null
        return openStream(position)?.also { stream = it }
    }

    private fun openStream(position: Long): Stream? {
        val request =
            Request
                .Builder()
                .url(url)
                .header("Range", rangeHeader(position))
                .build()
        val call = httpClient.newCall(request)
        // 发布与取消同一把锁：若 newCall 返回前已 cancel，则创建后立即 cancel并中止。
        val alreadyReleased =
            synchronized(callLock) {
                if (released) {
                    true
                } else {
                    activeCall = call
                    false
                }
            }
        if (alreadyReleased) {
            call.cancel()
            throw IOException("WebDAV 播放源已关闭：$path")
        }
        val response =
            try {
                executeWebDavCall(call, url)
            } catch (error: Exception) {
                clearCall(call)
                throw error
            }
        try {
            when (response.code) {
                206 -> {
                    supportsRange = true
                    val range = ContentRange.parse(response.header("Content-Range")) ?: throw IOException("WebDAV 范围响应无效：$path")
                    val start = range.start
                    if (start > position) throw IOException("WebDAV 服务器返回的数据范围不正确：$path")
                    val limit = if (range.endInclusive == Long.MAX_VALUE) Long.MAX_VALUE else range.endInclusive + 1
                    val body = response.body.byteStream()
                    if (!skipFully(body, position - start, onBytesRead) || released) {
                        clearCall(call)
                        response.close()
                        return null
                    }
                    return Stream(response, body, position, limit)
                }

                // 服务器忽略 Range：跳过前 position 字节（正确但慢），同时标记不支持 206 以阻止并发多流
                200 -> {
                    supportsRange = false
                    val limit = if (size > 0) size else Long.MAX_VALUE
                    val body = response.body.byteStream()
                    if (!skipFully(body, position, onBytesRead) || released) {
                        clearCall(call)
                        response.close()
                        return null
                    }
                    return Stream(response, body, position, limit)
                }

                416 -> {
                    clearCall(call)
                    response.close()
                    return null
                }

                else -> throw webDavHttpError(response.code, path, directory = false)
            }
        } catch (error: Exception) {
            clearCall(call)
            response.close()
            throw error
        }
    }

    private fun clearCall(call: Call) {
        synchronized(callLock) { if (activeCall === call) activeCall = null }
    }

    /** 分段与连续空洞均使用调用方的排他终点；元数据短读另受每次请求的预算约束。 */
    private fun rangeHeader(position: Long): String {
        if (requestEndExclusive > position) {
            val length = requestEndExclusive - position
            val count = if (requestBudget > 0) minOf(length, requestBudget.toLong()) else length
            return "bytes=$position-${position + count - 1}"
        }
        return "bytes=$position-"
    }

    private fun releaseStream() {
        synchronized(callLock) { activeCall = null }
        val current = stream ?: return
        stream = null
        current.close()
    }

    /** 已打开的顺序响应；[next] 为文件中下一个待读字节位置，[limit] 为本次响应声明的结束位置（不含）。 */
    private class Stream(
        private val response: Response,
        val body: InputStream,
        var next: Long,
        val limit: Long,
    ) : Closeable {
        override fun close() {
            runCatching { body.close() }
            response.close()
        }
    }

    internal companion object {
        private const val SKIP_CHUNK_BYTES = 8 * 1024

        /** 元数据短读的默认单次 Range 上界，与 [CachedSource] 默认块大小一致。 */
        internal const val METADATA_REQUEST_BUDGET = 64 * 1024

        /** 允许调用方传入的元数据 Range 上界最大值（匹配封面 8MiB 限制）。 */
        internal const val MAX_METADATA_REQUEST_BUDGET = 8 * 1024 * 1024

        /** 有界响应/截断重开的最大次数，避免服务端异常时死循环。 */
        private const val MAX_REOPENS = 4

        /** 消费并丢弃 [skip] 字节，真实消费字节全部计入 [onBytesRead]；跳过阶段即达末尾返回 false。 */
        fun skipFully(
            input: InputStream,
            skip: Long,
            onBytesRead: ((Int) -> Unit)? = null,
        ): Boolean {
            var remaining = skip
            if (remaining <= 0) return true
            val discard = ByteArray(minOf(remaining, SKIP_CHUNK_BYTES.toLong()).toInt())
            while (remaining > 0) {
                val toRead = minOf(remaining, discard.size.toLong()).toInt()
                val count = input.read(discard, 0, toRead)
                if (count == -1) return false
                if (count > 0) {
                    onBytesRead?.invoke(count)
                    remaining -= count
                } else {
                    // 自定义非阻塞流偶发返回 0 时退化单字节 read，防止跳过阶段忙等且不漏记消费字节
                    if (input.read() == -1) return false
                    onBytesRead?.invoke(1)
                    remaining--
                }
            }
            return true
        }
    }
}

internal fun executeWebDavCall(
    call: Call,
    server: HttpUrl,
): Response =
    try {
        call.execute()
    } catch (error: UnknownHostException) {
        throw IOException("无法解析 WebDAV 服务器地址 ${server.host}", error)
    } catch (error: SSLException) {
        throw IOException("WebDAV 服务器 SSL 连接失败（证书无效？）：${server.host}", error)
    } catch (error: InterruptedIOException) {
        throw IOException("连接 WebDAV 服务器超时 ${server.host}:${server.port}", error)
    } catch (error: IOException) {
        if (call.isCanceled()) throw IOException("WebDAV 请求已取消", error)
        throw IOException("无法连接 WebDAV 服务器 ${server.host}:${server.port}", error)
    }

internal fun webDavHttpError(
    code: Int,
    path: String,
    directory: Boolean,
): IOException {
    val what = if (directory) "目录" else "文件"
    val shown = path.ifEmpty { "/" }
    return when (code) {
        401 -> SourceHttpException(code, "WebDAV 认证失败（401），请检查用户名和密码")
        403 -> SourceHttpException(code, "WebDAV 无访问权限（403）：$shown")
        404 -> FileNotFoundException("WebDAV ${what}不存在（404）：$shown")
        405 -> SourceHttpException(code, "服务器不支持该 WebDAV 操作（405），请检查地址是否为 WebDAV 目录")
        429 -> SourceHttpException(code, "WebDAV 服务器请求过于频繁（429）")
        in 500..599 -> SourceHttpException(code, "WebDAV 服务器错误（$code）")
        else -> SourceHttpException(code, "WebDAV 请求失败（$code）：$shown")
    }
}
