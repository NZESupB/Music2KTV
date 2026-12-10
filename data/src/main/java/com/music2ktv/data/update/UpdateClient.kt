package com.music2ktv.data.update

import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.update.GitHubReleaseParser
import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.MirrorNode
import com.music2ktv.engine.update.MirrorUrlRewriter
import com.music2ktv.engine.update.RequestPurpose
import com.music2ktv.engine.update.UpdateAsset
import com.music2ktv.engine.update.UpdateRelease
import com.music2ktv.engine.update.UpdateRequestBudget
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.ForwardingSource
import okio.buffer
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** 元数据拉取成功结果，包含命中的加速节点信息。 */
internal data class ReleaseFetchOutcome(
    val releases: List<UpdateRelease>,
    val node: MirrorNode,
)

/** APK 流式下载完成结果。 */
internal data class DownloadOutcome(
    val file: File,
    val totalBytes: Long,
    val node: MirrorNode,
)

/** 取消句柄：可从主线程安全中断正在进行的 OkHttp 请求。 */
internal class UpdateCallHandle {
    private val cancelled = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    val isCancelled: Boolean get() = cancelled.get()

    fun attach(call: Call) {
        activeCall.set(call)
        if (cancelled.get()) {
            call.cancel()
        }
    }

    fun detach(call: Call) {
        activeCall.compareAndSet(call, null)
    }

    fun cancel() {
        cancelled.set(true)
        activeCall.get()?.cancel()
    }
}

/**
 * 更新网络客户端：实现中国大陆多节点镜像故障转移、Web Release 兜底、跨节点 206 续传、
 * 停滞切换与强制 HTTPS 重定向护栏。
 */
internal class UpdateClient(
    baseClient: OkHttpClient = defaultClient(),
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val clockNs: () -> Long = System::nanoTime,
    /** 允许测试注入自定义 URL 改写与重定向校验（连接本地 MockWebServer）；生产默认严格官方白名单。 */
    private val urlRewriter: (String, MirrorNode) -> String? = MirrorUrlRewriter::rewrite,
    private val redirectAllowed: (String, MirrorNode) -> Boolean = MirrorUrlRewriter::isAllowedRedirectUrl,
    private val nodesProvider: (RequestPurpose, MirrorMode, String?, String?, Set<String>) -> List<MirrorNode> =
        MirrorUrlRewriter::candidateNodes,
    private val metadataBudgetMs: Long = METADATA_TOTAL_BUDGET_MS,
    private val stallNoBytesMs: Long = STALL_NO_BYTES_MS,
    private val stallLowSpeedMs: Long = STALL_LOW_SPEED_MS,
) {
    private val metadataClient: OkHttpClient =
        baseClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(METADATA_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(METADATA_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(METADATA_CALL_TIMEOUT_SEC, TimeUnit.SECONDS)
            .build()

    private val downloadClient: OkHttpClient =
        baseClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(DOWNLOAD_CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(DOWNLOAD_READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.MILLISECONDS)
            .build()

    @Volatile
    private var stickyApiNodeId: String? = null

    @Volatile
    private var stickyDownloadNodeId: String? = null

    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    /**
     * 拉取官方 Release 元数据（总预算 <= 20s）：
     * 1. 按健康顺序轮询 API 镜像节点 → 直连 GitHub API；
     * 2. 若仅查正式版且全部 API 通道不可用，经 `ghfast` 等独立节点走 `releases/latest + expanded_assets` 兜底。
     */
    @Throws(IOException::class)
    fun fetchReleases(
        mode: MirrorMode,
        customMirrorPrefix: String?,
        includePrerelease: Boolean,
        userAgent: String,
        handle: UpdateCallHandle = UpdateCallHandle(),
    ): ReleaseFetchOutcome {
        val errors = mutableListOf<String>()

        // 阶段 1：GitHub REST API（主协议）
        val apiNodes =
            nodesProvider(
                RequestPurpose.API_METADATA,
                mode,
                customMirrorPrefix,
                stickyApiNodeId,
                activeCooldowns(),
            )
        val webNodes =
            if (includePrerelease) {
                emptyList()
            } else {
                nodesProvider(RequestPurpose.WEB_FALLBACK, mode, customMirrorPrefix, null, activeCooldowns())
            }
        val budget = UpdateRequestBudget((apiNodes + webNodes).map { it.isDirect }, metadataBudgetMs, clockNs = clockNs)
        for ((index, node) in apiNodes.withIndex()) {
            if (handle.isCancelled) throw CancellationException("更新检查已取消")
            val window = budget.beginAttempt(index) ?: continue
            val url = urlRewriter(MirrorUrlRewriter.API_RELEASES_URL, node) ?: continue
            try {
                val body =
                    fetchTextWithSafeRedirects(
                        client = metadataClient,
                        initialUrl = url,
                        node = node,
                        acceptHeader = "application/vnd.github+json",
                        userAgent = userAgent,
                        requireJsonContentType = true,
                        handle = handle,
                        window = window,
                    )
                val releases = GitHubReleaseParser.parseApiReleases(body)
                requireRemainingNanos(window)
                recordSuccess(node, isApi = true)
                return ReleaseFetchOutcome(releases, node)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (handle.isCancelled) throw CancellationException("更新检查已取消")
                recordFailure(node)
                errors += "${node.label}: ${e.message ?: e.javaClass.simpleName}"
            }
        }

        // 阶段 2：Web Release JSON + expanded_assets 兜底（仅正式版通道）
        if (!includePrerelease) {
            for ((index, node) in webNodes.withIndex()) {
                if (handle.isCancelled) throw CancellationException("更新检查已取消")
                val window = budget.beginAttempt(apiNodes.size + index) ?: continue
                val latestUrl = urlRewriter(MirrorUrlRewriter.WEB_LATEST_RELEASE_URL, node) ?: continue
                try {
                    val latestJson =
                        fetchTextWithSafeRedirects(
                            client = metadataClient,
                            initialUrl = latestUrl,
                            node = node,
                            acceptHeader = "application/json",
                            userAgent = userAgent,
                            requireJsonContentType = true,
                            handle = handle,
                            window = window,
                        )
                    val tag = GitHubReleaseParser.parseWebLatestTag(latestJson)
                    val officialExpanded = MirrorUrlRewriter.expandedAssetsUrl(tag) ?: throw IOException("非法版本标签：$tag")
                    val expandedUrl = urlRewriter(officialExpanded, node) ?: throw IOException("镜像地址非法")
                    val expandedHtml =
                        fetchTextWithSafeRedirects(
                            client = metadataClient,
                            initialUrl = expandedUrl,
                            node = node,
                            acceptHeader = "text/html,application/xhtml+xml",
                            userAgent = userAgent,
                            requireJsonContentType = false,
                            handle = handle,
                            window = window,
                        )
                    val release = GitHubReleaseParser.parseExpandedAssetsHtml(tag, expandedHtml)
                    requireRemainingNanos(window)
                    clearCooldown(node)
                    return ReleaseFetchOutcome(listOf(release), node)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (handle.isCancelled) throw CancellationException("更新检查已取消")
                    recordFailure(node)
                    errors += "${node.label}(兜底): ${e.message ?: e.javaClass.simpleName}"
                }
            }
        }

        val detail = errors.lastOrNull()?.take(120) ?: "网络连接不可用"
        throw IOException("无法连接更新服务器（$detail）")
    }

    /**
     * 流式下载 APK 至 [partFile]：
     * - 跨节点 HTTP 206 断点续传（返回 200 时自动截断从 0 重写，416 时删旧重下）；
     * - 停滞看门狗（15s 无字节或持续 < 8KB/s 超 20s 主动切换下一节点）；
     * - 严格执行 100MiB 下载上限与 HTTPS 重定向护栏。
     */
    @Throws(IOException::class)
    fun downloadApk(
        asset: UpdateAsset,
        partFile: File,
        mode: MirrorMode,
        customMirrorPrefix: String?,
        userAgent: String,
        handle: UpdateCallHandle,
        excludedNodeIds: Set<String> = emptySet(),
        onNodeSelected: (MirrorNode) -> Unit = {},
        onProgress: (downloadedBytes: Long, totalBytes: Long, bytesPerSec: Long?) -> Unit = { _, _, _ -> },
    ): DownloadOutcome {
        val candidates =
            nodesProvider(
                RequestPurpose.APK_DOWNLOAD,
                mode,
                customMirrorPrefix,
                stickyDownloadNodeId,
                activeCooldowns(),
            ).filter { it.id !in excludedNodeIds }
        if (candidates.isEmpty()) {
            throw IOException("没有可用的更新下载节点，请切换线路或稍后重试")
        }

        partFile.parentFile?.mkdirs()
        val errors = mutableListOf<String>()

        for (node in candidates) {
            if (handle.isCancelled) throw CancellationException("下载已取消")
            val url = urlRewriter(asset.downloadUrl, node) ?: continue
            onNodeSelected(node)
            try {
                val total =
                    downloadFromNode(
                        url = url,
                        node = node,
                        expectedSize = asset.sizeBytes,
                        partFile = partFile,
                        userAgent = userAgent,
                        handle = handle,
                        onProgress = onProgress,
                    )
                recordSuccess(node, isApi = false)
                return DownloadOutcome(partFile, total, node)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (handle.isCancelled) throw CancellationException("下载已取消")
                recordFailure(node)
                errors += "${node.label}: ${e.message ?: e.javaClass.simpleName}"
            }
        }
        val detail = errors.lastOrNull()?.take(120) ?: "所有下载节点均不可用"
        throw IOException("安装包下载失败（$detail）")
    }

    private fun downloadFromNode(
        url: String,
        node: MirrorNode,
        expectedSize: Long,
        partFile: File,
        userAgent: String,
        handle: UpdateCallHandle,
        onProgress: (Long, Long, Long?) -> Unit,
    ): Long {
        var retriedAfter416 = false
        while (true) {
            if (handle.isCancelled) throw CancellationException("下载已取消")
            var existingLen = if (partFile.exists()) partFile.length() else 0L
            if (expectedSize > 0L && existingLen == expectedSize) {
                onProgress(existingLen, expectedSize, null)
                return existingLen
            }
            if ((expectedSize > 0L && existingLen > expectedSize) || existingLen > MAX_APK_BYTES) {
                partFile.delete()
                existingLen = 0L
            }

            val extraHeaders =
                if (existingLen > 0L) {
                    mapOf("Range" to "bytes=$existingLen-")
                } else {
                    emptyMap()
                }
            executeWithSafeRedirects(
                client = downloadClient,
                initialUrl = url,
                node = node,
                acceptHeader = "application/octet-stream,application/vnd.android.package-archive,*/*",
                userAgent = userAgent,
                extraHeaders = extraHeaders,
                handle = handle,
            ).use { response ->
                val code = response.code
                if (code == 416 && existingLen > 0L && !retriedAfter416) {
                    partFile.delete()
                    retriedAfter416 = true
                    return@use
                }
                if (code != 200 && code != 206) {
                    throw IOException("HTTP $code")
                }
                // 拦截返回 HTML 错误页的伪 200 镜像
                val contentType = response.header("Content-Type").orEmpty().lowercase()
                if (contentType.contains("text/html")) {
                    throw IOException("节点返回了网页而非安装包")
                }

                val appendMode: Boolean
                val startOffset: Long
                val resolvedTotal: Long
                if (code == 206 && existingLen > 0L) {
                    val range = parseContentRange(response.header("Content-Range"))
                    if (range != null &&
                        range.start == existingLen &&
                        (expectedSize <= 0L || range.total <= 0L || range.total == expectedSize)
                    ) {
                        appendMode = true
                        startOffset = existingLen
                        resolvedTotal =
                            when {
                                range.total > 0L -> range.total
                                expectedSize > 0L -> expectedSize
                                response.body.contentLength() > 0L -> existingLen + response.body.contentLength()
                                else -> -1L
                            }
                    } else {
                        throw IOException("节点返回了不匹配的断点范围")
                    }
                } else {
                    // 节点返回 200（忽略 Range）或从 0 开始：必须截断从头重写，绝不把全量拼到 .part 尾部
                    appendMode = false
                    startOffset = 0L
                    val bodyLen = response.body.contentLength()
                    resolvedTotal =
                        when {
                            expectedSize > 0L -> expectedSize
                            bodyLen > 0L -> bodyLen
                            else -> -1L
                        }
                }
                if (resolvedTotal > MAX_APK_BYTES) {
                    throw IOException("安装包体积超过安全上限（100MB）")
                }

                val bodyStream = response.body.byteStream()
                return streamToFile(
                    input = bodyStream,
                    partFile = partFile,
                    append = appendMode,
                    startOffset = startOffset,
                    resolvedTotal = resolvedTotal,
                    handle = handle,
                    onProgress = onProgress,
                )
            }
            if (!retriedAfter416) break
        }
        throw IOException("断点续传重置失败")
    }

    private fun streamToFile(
        input: InputStream,
        partFile: File,
        append: Boolean,
        startOffset: Long,
        resolvedTotal: Long,
        handle: UpdateCallHandle,
        onProgress: (Long, Long, Long?) -> Unit,
    ): Long {
        val tracker = BufferingSpeedTracker(clockNs = clockNs)
        tracker.setBuffering(true)
        var written = startOffset
        var lastReportNs = clockNs()
        var bytesSinceReport = 0L
        var lastDataNs = lastReportNs
        var lowSpeedSinceNs = -1L

        val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
        FileOutputStream(partFile, append).use { out ->
            while (true) {
                if (handle.isCancelled) throw CancellationException("下载已取消")
                val n = input.read(buffer)
                val nowNs = clockNs()
                if (n < 0) break
                if (n == 0) {
                    if ((nowNs - lastDataNs) / 1_000_000L >= stallNoBytesMs) {
                        throw IOException("下载停滞超时")
                    }
                    continue
                }
                lastDataNs = nowNs
                if (written + n > MAX_APK_BYTES) {
                    throw IOException("安装包体积超过安全上限（100MB）")
                }
                out.write(buffer, 0, n)
                written += n
                bytesSinceReport += n
                tracker.onBytesRead(n)

                val elapsedSinceReportMs = (nowNs - lastReportNs) / 1_000_000L
                if (elapsedSinceReportMs >= PROGRESS_THROTTLE_MS || bytesSinceReport >= PROGRESS_THROTTLE_BYTES) {
                    val speed = tracker.sampleBytesPerSecond()
                    onProgress(written, resolvedTotal, speed)
                    lastReportNs = nowNs
                    bytesSinceReport = 0L

                    if (speed != null && speed < STALL_LOW_SPEED_BPS) {
                        if (lowSpeedSinceNs < 0L) {
                            lowSpeedSinceNs = nowNs
                        } else if ((nowNs - lowSpeedSinceNs) / 1_000_000L >= stallLowSpeedMs) {
                            throw IOException("下载速度持续过慢")
                        }
                    } else {
                        lowSpeedSinceNs = -1L
                    }
                }
            }
            out.fd.sync()
        }
        onProgress(written, if (resolvedTotal > 0L) resolvedTotal else written, tracker.sampleBytesPerSecond())
        if (resolvedTotal > 0L && written < resolvedTotal) {
            throw IOException("连接提前断开（已下载 $written / $resolvedTotal 字节）")
        }
        return written
    }

    private fun fetchTextWithSafeRedirects(
        client: OkHttpClient,
        initialUrl: String,
        node: MirrorNode,
        acceptHeader: String,
        userAgent: String,
        requireJsonContentType: Boolean,
        handle: UpdateCallHandle,
        window: UpdateRequestBudget.Window,
    ): String {
        executeWithSafeRedirects(
            client = client,
            initialUrl = initialUrl,
            node = node,
            acceptHeader = acceptHeader,
            userAgent = userAgent,
            extraHeaders = emptyMap(),
            handle = handle,
            window = window,
        ).use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code}")
            }
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            if (requireJsonContentType && !contentType.contains("json")) {
                throw IOException("响应类型非 JSON（$contentType）")
            }
            return readLimitedText(response.body.byteStream(), MAX_METADATA_BYTES, window, handle)
        }
    }

    private fun executeWithSafeRedirects(
        client: OkHttpClient,
        initialUrl: String,
        node: MirrorNode,
        acceptHeader: String,
        userAgent: String,
        extraHeaders: Map<String, String>,
        handle: UpdateCallHandle,
        window: UpdateRequestBudget.Window? = null,
    ): Response {
        var currentUrl = initialUrl
        var redirects = 0
        while (true) {
            if (handle.isCancelled) throw CancellationException("请求已取消")
            val reqBuilder =
                Request
                    .Builder()
                    .url(currentUrl)
                    .header("Accept", acceptHeader)
                    .header("User-Agent", userAgent)
            extraHeaders.forEach { (k, v) -> reqBuilder.header(k, v) }
            val call = client.newCall(reqBuilder.build())
            window?.let { call.timeout().timeout(requireRemainingNanos(it), TimeUnit.NANOSECONDS) }
            handle.attach(call)
            // 保持句柄注册到 response/body 完成。取消下载可能发生在 headers 已返回、body
            // 仍阻塞读取的窗口内，此时仍必须能通过同一个 Call.cancel() 中断底层 IO。
            val response =
                try {
                    val raw = call.execute()
                    val body = raw.body
                    val source =
                        object : ForwardingSource(body.source()) {
                            override fun close() {
                                try {
                                    super.close()
                                } finally {
                                    handle.detach(call)
                                }
                            }
                        }.buffer()
                    raw
                        .newBuilder()
                        .body(
                            object : ResponseBody() {
                                override fun contentType() = body.contentType()

                                override fun contentLength() = body.contentLength()

                                override fun source() = source
                            },
                        ).build()
                } catch (e: Throwable) {
                    handle.detach(call)
                    if (e is IOException && handle.isCancelled) throw CancellationException("请求已取消")
                    throw e
                }
            if (response.code in REDIRECT_CODES) {
                val location = response.header("Location")
                val resolved =
                    location?.let {
                        response.request.url
                            .resolve(it)
                            ?.toString()
                    }
                response.close()
                if (resolved == null) throw IOException("重定向目标缺失")
                if (++redirects > MAX_REDIRECTS) throw IOException("重定向次数过多")
                if (!redirectAllowed(resolved, node)) {
                    throw IOException("已拦截不安全的重定向目标")
                }
                currentUrl = resolved
                continue
            }
            return response
        }
    }

    private fun readLimitedText(
        input: InputStream,
        maxBytes: Int,
        window: UpdateRequestBudget.Window,
        handle: UpdateCallHandle,
    ): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            if (handle.isCancelled) throw CancellationException("请求已取消")
            requireRemainingNanos(window)
            val n = input.read(buf)
            requireRemainingNanos(window)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("元数据响应超过安全上限")
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun requireRemainingNanos(window: UpdateRequestBudget.Window): Long =
        window.remainingNanos().takeIf { it > 0L } ?: throw InterruptedIOException("更新检查预算已耗尽")

    private fun activeCooldowns(): Set<String> {
        val now = clockMs()
        val cooled = HashSet<String>()
        val iter = cooldownUntilMs.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value > now) {
                cooled += entry.key
            } else {
                iter.remove()
            }
        }
        return cooled
    }

    private fun recordSuccess(
        node: MirrorNode,
        isApi: Boolean,
    ) {
        clearCooldown(node)
        if (isApi) {
            stickyApiNodeId = node.id
        } else {
            stickyDownloadNodeId = node.id
        }
    }

    private fun recordFailure(node: MirrorNode) {
        cooldownUntilMs[node.id] = clockMs() + NODE_COOLDOWN_MS
        if (stickyApiNodeId == node.id) stickyApiNodeId = null
        if (stickyDownloadNodeId == node.id) stickyDownloadNodeId = null
    }

    private fun clearCooldown(node: MirrorNode) {
        cooldownUntilMs.remove(node.id)
    }

    private data class ContentRangeInfo(
        val start: Long,
        val end: Long,
        val total: Long,
    )

    private fun parseContentRange(header: String?): ContentRangeInfo? {
        val match = CONTENT_RANGE_REGEX.matchEntire(header?.trim().orEmpty()) ?: return null
        val start = match.groupValues[1].toLongOrNull() ?: return null
        val end = match.groupValues[2].toLongOrNull() ?: return null
        val total = if (match.groupValues[3] == "*") -1L else match.groupValues[3].toLongOrNull() ?: return null
        if (start < 0L || end < start) return null
        return ContentRangeInfo(start, end, total)
    }

    companion object {
        const val MAX_METADATA_BYTES = 1024 * 1024 // 1 MiB
        const val MAX_APK_BYTES = 100L * 1024L * 1024L // 100 MiB

        private const val METADATA_CONNECT_TIMEOUT_SEC = 4L
        private const val METADATA_READ_TIMEOUT_SEC = 6L
        private const val METADATA_CALL_TIMEOUT_SEC = 8L
        private const val METADATA_TOTAL_BUDGET_MS = 20_000L

        private const val DOWNLOAD_CONNECT_TIMEOUT_SEC = 6L
        private const val DOWNLOAD_READ_TIMEOUT_SEC = 12L
        private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024
        private const val PROGRESS_THROTTLE_MS = 150L
        private const val PROGRESS_THROTTLE_BYTES = 64L * 1024L
        private const val STALL_NO_BYTES_MS = 15_000L
        private const val STALL_LOW_SPEED_MS = 20_000L
        private const val STALL_LOW_SPEED_BPS = 8L * 1024L

        private const val NODE_COOLDOWN_MS = 10L * 60L * 1000L
        private const val MAX_REDIRECTS = 5
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
        private val CONTENT_RANGE_REGEX = Regex("""(?i)bytes\s+(\d+)-(\d+)/(\d+|\*)""")

        fun defaultClient(): OkHttpClient =
            OkHttpClient
                .Builder()
                .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
    }
}
