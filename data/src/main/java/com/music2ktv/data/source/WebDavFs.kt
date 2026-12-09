package com.music2ktv.data.source

import com.music2ktv.engine.io.RandomAccessSource
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.StringReader
import java.net.UnknownHostException
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLException
import javax.xml.parsers.ParserConfigurationException
import javax.xml.parsers.SAXParserFactory

/** 标注流式数据源是否确认服务端支持 HTTP 206 Range（供并发回填决定是否启动多流）。 */
internal interface RangeSupportAware {
    /** true=已确认 206 支持 Range，false=服务端忽略 Range 返回 200，null=尚未收到响应。 */
    val supportsRange: Boolean?
}

/** 携带 HTTP 状态码的 WebDAV 异常，便于并发回填识别 429/503 并静默降级为单流。 */
internal class WebDavHttpException(
    val statusCode: Int,
    message: String,
) : IOException(message)

/**
 * WebDAV 文件系统：PROPFIND（Depth: 1）逐级列目录，GET + Range 随机读。
 *
 * [config] 的 baseUrl 视为目录；传入 [controlClient]/[mediaClient] 时复用连接池，不在 [close] 中关闭它们。
 */
class WebDavFs internal constructor(
    private val config: SourceConfig.WebDav,
    controlClient: OkHttpClient?,
    mediaClient: OkHttpClient?,
    authenticator: WebDavAuthenticator?,
    private val onBytesRead: ((Int) -> Unit)?,
) : SourceFs {
    constructor(
        config: SourceConfig.WebDav,
        client: OkHttpClient? = null,
        onBytesRead: ((Int) -> Unit)? = null,
    ) : this(
        config = config,
        controlClient = client,
        mediaClient = client,
        authenticator = null,
        onBytesRead = onBytesRead,
    )

    private val ownsClient = controlClient == null && mediaClient == null
    private val baseUrl: HttpUrl = parseBaseUrl(config.baseUrl)
    private val auth: WebDavAuthenticator? =
        config.username?.takeIf { it.isNotEmpty() }?.let { user ->
            authenticator ?: WebDavAuthenticator(user, config.password.orEmpty())
        }
    private val controlClient: OkHttpClient
    private val mediaClient: OkHttpClient

    init {
        val rawControl = controlClient ?: OkHttpClient()
        val rawMedia = mediaClient ?: rawControl
        this.controlClient = attachAuth(rawControl, auth)
        this.mediaClient = if (rawMedia === rawControl) this.controlClient else attachAuth(rawMedia, auth)
    }

    private fun attachAuth(
        base: OkHttpClient,
        auth: WebDavAuthenticator?,
    ): OkHttpClient =
        if (auth == null) {
            base
        } else {
            base
                .newBuilder()
                .authenticator(auth)
                .addInterceptor(auth)
                .build()
        }

    override fun list(path: String): List<FsEntry> {
        val dir = checkedPath(path)
        val request =
            Request
                .Builder()
                .url(resolve(dir, directory = true))
                .header("Depth", "1")
                .method("PROPFIND", PROPFIND_BODY.toRequestBody(XML_TYPE))
                .build()
        return execute(request).use { response ->
            when (response.code) {
                207 -> {
                    val body = response.body.string()
                    parseMultistatus(body, baseUrl, dir)
                }

                200 -> throw IOException("服务器未返回 WebDAV 目录列表（200），请检查地址是否为 WebDAV 目录")

                else -> throw httpError(response.code, dir, directory = true)
            }
        }
    }

    override fun openRandomAccess(
        path: String,
        size: Long,
    ): RandomAccessSource = openRandomAccess(path, size, SourceReadIntent.PLAYBACK, metadataMaxBytes = 0)

    override fun openRandomAccess(
        path: String,
        size: Long,
        intent: SourceReadIntent,
    ): RandomAccessSource = openRandomAccess(path, size, intent, metadataMaxBytes = 0)

    override fun openRandomAccess(
        path: String,
        size: Long,
        intent: SourceReadIntent,
        metadataMaxBytes: Int,
    ): RandomAccessSource = openSource(path, size, intent, metadataMaxBytes, size)

    override fun openPlayback(
        path: String,
        size: Long,
        requestEndExclusive: Long,
    ): RandomAccessSource = openSource(path, size, SourceReadIntent.PLAYBACK, 0, requestEndExclusive)

    private fun openSource(
        path: String,
        size: Long,
        intent: SourceReadIntent,
        metadataMaxBytes: Int,
        requestEndExclusive: Long,
    ): RandomAccessSource {
        val checked = checkedPath(path)
        val httpClient = if (intent == SourceReadIntent.PLAYBACK) mediaClient else controlClient
        return RangeSource(
            httpClient = httpClient,
            url = resolve(checked, directory = false),
            path = checked,
            size = size,
            intent = intent,
            metadataMaxBytes = metadataMaxBytes,
            requestEndExclusive = requestEndExclusive,
        )
    }

    override fun close() {
        if (!ownsClient) return
        controlClient.dispatcher.executorService.shutdown()
        controlClient.connectionPool.evictAll()
        if (mediaClient !== controlClient) {
            mediaClient.dispatcher.executorService.shutdown()
            mediaClient.connectionPool.evictAll()
        }
    }

    private fun resolve(
        path: String,
        directory: Boolean,
    ): HttpUrl {
        val builder = baseUrl.newBuilder()
        // addPathSegment 负责逐段百分号编码（中文、空格、#、? 等）
        if (path.isNotEmpty()) path.split('/').forEach(builder::addPathSegment)
        if (directory && path.isNotEmpty()) builder.addPathSegment("")
        return builder.build()
    }

    private fun execute(request: Request): Response = executeCall(controlClient.newCall(request))

    private fun executeCall(call: Call): Response =
        try {
            call.execute()
        } catch (e: UnknownHostException) {
            throw IOException("无法解析 WebDAV 服务器地址 ${baseUrl.host}", e)
        } catch (e: SSLException) {
            throw IOException("WebDAV 服务器 SSL 连接失败（证书无效？）：${baseUrl.host}", e)
        } catch (e: InterruptedIOException) {
            throw IOException("连接 WebDAV 服务器超时 ${baseUrl.host}:${baseUrl.port}", e)
        } catch (e: IOException) {
            if (call.isCanceled()) throw IOException("WebDAV 请求已取消", e)
            throw IOException("无法连接 WebDAV 服务器 ${baseUrl.host}:${baseUrl.port}", e)
        }

    private inner class RangeSource(
        private val httpClient: OkHttpClient,
        private val url: HttpUrl,
        private val path: String,
        private val size: Long,
        intent: SourceReadIntent,
        metadataMaxBytes: Int,
        private val requestEndExclusive: Long,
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
            require(position >= 0 && length >= 0) { "非法读取范围 position=$position length=$length" }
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
                val n = readFrom(active, position, buffer, offset, want)
                if (n > 0) return n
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
                val n =
                    try {
                        active.body.read(buffer, offset, length)
                    } catch (e: IOException) {
                        releaseStream()
                        if (released) throw IOException("WebDAV 播放源已关闭：$path", e)
                        throw IOException("WebDAV 读取中断：$path", e)
                    }
                if (n < 0) return -1
                if (n > 0) {
                    onBytesRead?.invoke(n)
                    active.next = position + n
                    return n
                }
                // 极少数非阻塞底层流返回 0 时退化单字节 read，防止忙等
                val single =
                    try {
                        active.body.read()
                    } catch (e: IOException) {
                        releaseStream()
                        if (released) throw IOException("WebDAV 播放源已关闭：$path", e)
                        throw IOException("WebDAV 读取中断：$path", e)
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
                    executeCall(call)
                } catch (e: Exception) {
                    clearCall(call)
                    throw e
                }
            try {
                when (response.code) {
                    206 -> {
                        supportsRange = true
                        val start = contentRangeStart(response.header("Content-Range")) ?: position
                        if (start > position) throw IOException("WebDAV 服务器返回的数据范围不正确：$path")
                        val limit = contentRangeEnd(response.header("Content-Range"))?.plus(1) ?: Long.MAX_VALUE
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

                    else -> throw httpError(response.code, path, directory = false)
                }
            } catch (e: Exception) {
                clearCall(call)
                response.close()
                throw e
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
        private val XML_TYPE = "application/xml; charset=utf-8".toMediaType()
        private val PROPFIND_BODY =
            """
            <?xml version="1.0" encoding="utf-8"?>
            <d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/></d:prop></d:propfind>
            """.trimIndent()

        private fun parseBaseUrl(raw: String): HttpUrl {
            val trimmed = raw.trim()
            val url = (if (trimmed.endsWith("/")) trimmed else "$trimmed/").toHttpUrlOrNull()
            return url ?: throw IOException("WebDAV 地址无效：$raw")
        }

        private fun checkedPath(path: String): String {
            val normalized = FsPaths.normalize(path)
            require(normalized.split('/').none { it == ".." }) { "非法路径：$path" }
            return normalized
        }

        private fun httpError(
            code: Int,
            path: String,
            directory: Boolean,
        ): IOException {
            val what = if (directory) "目录" else "文件"
            val shown = path.ifEmpty { "/" }
            return when (code) {
                401 -> WebDavHttpException(code, "WebDAV 认证失败（401），请检查用户名和密码")
                403 -> WebDavHttpException(code, "WebDAV 无访问权限（403）：$shown")
                404 -> FileNotFoundException("WebDAV ${what}不存在（404）：$shown")
                405 -> WebDavHttpException(code, "服务器不支持该 WebDAV 操作（405），请检查地址是否为 WebDAV 目录")
                429 -> WebDavHttpException(code, "WebDAV 服务器请求过于频繁（429）")
                in 500..599 -> WebDavHttpException(code, "WebDAV 服务器错误（$code）")
                else -> WebDavHttpException(code, "WebDAV 请求失败（$code）：$shown")
            }
        }

        /** 解析 `bytes a-b/c` 的起点；缺失或格式不符返回 null。 */
        private fun contentRangeStart(header: String?): Long? =
            header
                ?.trim()
                ?.removePrefix("bytes")
                ?.trim()
                ?.substringBefore('-')
                ?.toLongOrNull()

        /** 解析 `bytes a-b/c` 的终点（b）；缺失或格式不符返回 null。 */
        private fun contentRangeEnd(header: String?): Long? =
            header
                ?.trim()
                ?.removePrefix("bytes")
                ?.trim()
                ?.substringAfter('-')
                ?.substringBefore('/')
                ?.toLongOrNull()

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
                val n = input.read(discard, 0, toRead)
                if (n == -1) return false
                if (n > 0) {
                    onBytesRead?.invoke(n)
                    remaining -= n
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

/**
 * 解析 PROPFIND 207 multistatus，返回 [dir] 的直接子项。
 *
 * href 可为绝对 URL 或绝对路径（百分号编码），按 [baseUrl] 计算源内相对路径；
 * 只采用 status 为 200 的 propstat；跳过请求目录本身。
 * 子项的 response 状态非 200 或没有任何成功的 propstat 时，以 [FsEntry.accessible] = false 返回。
 */
@Throws(IOException::class)
internal fun parseMultistatus(
    xml: String,
    baseUrl: HttpUrl,
    dir: String,
): List<FsEntry> {
    val handler = MultistatusHandler()
    try {
        val reader =
            SAXParserFactory
                .newInstance()
                .apply { isNamespaceAware = true }
                .newSAXParser()
                .xmlReader
        // 禁用外部实体防 XXE；load-external-dtd 仅 Xerces（JVM）识别，Android 的 Expat 不支持时忽略
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        try {
            reader.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
        } catch (_: SAXException) {
            // Expat 不识别该特性；其外部实体已由上面两项关闭
        }
        reader.setEntityResolver { _, _ -> InputSource(StringReader("")) }
        reader.contentHandler = handler
        reader.parse(InputSource(StringReader(xml)))
    } catch (e: SAXException) {
        throw IOException("WebDAV 响应解析失败", e)
    } catch (e: ParserConfigurationException) {
        throw IOException("WebDAV 响应解析失败", e)
    }
    val baseSegments = baseUrl.pathSegments.filter { it.isNotEmpty() }
    return handler.responses.mapNotNull { r ->
        val href = r.href?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
        // resolve 同时处理绝对 URL 与绝对路径；只比较路径，容忍代理改写主机名
        val segments = baseUrl.resolve(href)?.pathSegments?.filter { it.isNotEmpty() } ?: return@mapNotNull null
        if (segments.size <= baseSegments.size || segments.subList(0, baseSegments.size) != baseSegments) return@mapNotNull null
        val path = segments.drop(baseSegments.size).joinToString("/")
        if (path == dir || FsPaths.normalize(path.substringBeforeLast('/', "")) != dir) return@mapNotNull null
        FsEntry(
            path = path,
            name = FsPaths.name(path),
            isDirectory = r.isCollection,
            size = if (r.isCollection) 0 else r.contentLength ?: -1,
            modifiedMs = r.lastModified?.let(::parseHttpDate) ?: 0,
            // 被拒绝的子项（如 403）也要返回，否则扫描器会把其下已有歌曲当作已删除
            accessible = (r.status == null || r.status == 200) && r.hasProps,
        )
    }
}

/** RFC 1123 日期转毫秒；失败返回 0。SimpleDateFormat 非线程安全，每次新建。 */
internal fun parseHttpDate(text: String): Long {
    val format =
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("GMT")
            isLenient = false
        }
    return try {
        format.parse(text.trim())?.time ?: 0
    } catch (_: ParseException) {
        0
    }
}

private class MultistatusHandler : DefaultHandler() {
    class Entry {
        var href: String? = null
        var status: Int? = null
        var hasProps = false
        var isCollection = false
        var contentLength: Long? = null
        var lastModified: String? = null
    }

    val responses = mutableListOf<Entry>()

    private var current: Entry? = null
    private var inPropstat = false
    private var propstatStatus: Int? = null
    private var propCollection = false
    private var propLength: Long? = null
    private var propModified: String? = null
    private var inResourceType = false
    private val text = StringBuilder()

    override fun startElement(
        uri: String?,
        localName: String,
        qName: String?,
        attributes: Attributes?,
    ) {
        text.setLength(0)
        if (uri != DAV) return
        when (localName) {
            "response" -> current = Entry()

            "propstat" -> {
                inPropstat = true
                propstatStatus = null
                propCollection = false
                propLength = null
                propModified = null
            }

            "resourcetype" -> inResourceType = true

            "collection" -> if (inResourceType) propCollection = true
        }
    }

    override fun characters(
        ch: CharArray,
        start: Int,
        length: Int,
    ) {
        text.append(ch, start, length)
    }

    override fun endElement(
        uri: String?,
        localName: String,
        qName: String?,
    ) {
        val entry = current
        if (uri != DAV || entry == null) return
        val value = text.toString().trim()
        when (localName) {
            "href" -> if (!inPropstat) entry.href = value

            "status" -> if (inPropstat) propstatStatus = parseStatus(value) else entry.status = parseStatus(value)

            "resourcetype" -> inResourceType = false

            "getcontentlength" -> propLength = value.toLongOrNull()

            "getlastmodified" -> propModified = value

            "propstat" -> {
                inPropstat = false
                if (propstatStatus == 200) {
                    entry.hasProps = true
                    if (propCollection) entry.isCollection = true
                    propLength?.let { entry.contentLength = it }
                    propModified?.let { entry.lastModified = it }
                }
            }

            "response" -> {
                responses += entry
                current = null
            }
        }
        text.setLength(0)
    }

    /** `HTTP/1.1 200 OK` → 200。 */
    private fun parseStatus(line: String): Int? = line.split(' ', '\t').getOrNull(1)?.toIntOrNull()

    private companion object {
        const val DAV = "DAV:"
    }
}
