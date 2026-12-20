package com.music2ktv.data.update

import com.music2ktv.data.core.HttpClients
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.ContentRange
import com.music2ktv.engine.update.GitHubReleaseParser
import com.music2ktv.engine.update.MirrorConfig
import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.MirrorNode
import com.music2ktv.engine.update.MirrorUrlRewriter
import com.music2ktv.engine.update.RequestPurpose
import com.music2ktv.engine.update.UpdateAsset
import com.music2ktv.engine.update.UpdateRequestBudget
import kotlinx.coroutines.CancellationException
import okhttp3.OkHttpClient
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 更新网络客户端：实现中国大陆多节点镜像故障转移、Web Release 兜底、跨节点 206 续传、
 * 停滞切换与强制 HTTPS 重定向护栏。
 */
internal class UpdateClient(
    baseClient: OkHttpClient = defaultClient(),
    mirrorConfig: MirrorConfig = UpdateMirrorConfig.create(),
    private val officialUrls: MirrorUrlRewriter = MirrorUrlRewriter(mirrorConfig),
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val clockNs: () -> Long = System::nanoTime,
    /** 允许测试注入自定义 URL 改写与重定向校验（连接本地 MockWebServer）；生产默认严格官方白名单。 */
    private val urlRewriter: (String, MirrorNode) -> String? = officialUrls::rewrite,
    redirectAllowed: (String, MirrorNode) -> Boolean = officialUrls::isAllowedRedirectUrl,
    nodesProvider: (RequestPurpose, MirrorMode, String?, String?, Set<String>) -> List<MirrorNode> =
        officialUrls::candidateNodes,
    private val metadataBudgetMs: Long = METADATA_TOTAL_BUDGET_MS,
    private val stallNoBytesMs: Long = STALL_NO_BYTES_MS,
    private val stallLowSpeedMs: Long = STALL_LOW_SPEED_MS,
) : UpdateDownloader {
    private val releaseParser = GitHubReleaseParser(officialUrls)
    private val scheduler = MirrorFailoverScheduler(clockMs, nodesProvider)
    private val redirects = SafeRedirectExecutor(redirectAllowed)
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

    /**
     * 拉取官方 Release 元数据（总预算 <= 20s）：
     * 1. 按健康顺序轮询 API 镜像节点 → 直连 GitHub API；
     * 2. 若仅查正式版且全部 API 通道不可用，经 `ghfast` 等独立节点走 `releases/latest + expanded_assets` 兜底。
     */
    @Throws(IOException::class)
    override fun fetchReleases(
        mode: MirrorMode,
        customMirrorPrefix: String?,
        includePrerelease: Boolean,
        userAgent: String,
        handle: UpdateCallHandle,
    ): ReleaseFetchOutcome {
        val errors = mutableListOf<String>()

        // 阶段 1：GitHub REST API（主协议）
        val apiNodes =
            scheduler.candidates(
                RequestPurpose.API_METADATA,
                mode,
                customMirrorPrefix,
            )
        val webNodes =
            if (includePrerelease) {
                emptyList()
            } else {
                scheduler.candidates(RequestPurpose.WEB_FALLBACK, mode, customMirrorPrefix)
            }
        val budget = UpdateRequestBudget((apiNodes + webNodes).map { it.isDirect }, metadataBudgetMs, clockNs = clockNs)
        for ((index, node) in apiNodes.withIndex()) {
            if (handle.isCancelled) throw CancellationException("更新检查已取消")
            val window = budget.beginAttempt(index) ?: continue
            val url = urlRewriter(officialUrls.apiReleasesUrl, node) ?: continue
            try {
                val body =
                    redirects.fetchText(
                        client = metadataClient,
                        initialUrl = url,
                        node = node,
                        acceptHeader = "application/vnd.github+json",
                        userAgent = userAgent,
                        requireJsonContentType = true,
                        handle = handle,
                        window = window,
                    )
                val releases = releaseParser.parseApiReleases(body)
                SafeRedirectExecutor.requireRemainingNanos(window)
                scheduler.recordSuccess(node, RequestPurpose.API_METADATA)
                return ReleaseFetchOutcome(releases, node)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (handle.isCancelled) throw CancellationException("更新检查已取消")
                scheduler.recordFailure(node)
                errors += "${node.label}: ${e.message ?: e.javaClass.simpleName}"
            }
        }

        // 阶段 2：Web Release JSON + expanded_assets 兜底（仅正式版通道）
        if (!includePrerelease) {
            for ((index, node) in webNodes.withIndex()) {
                if (handle.isCancelled) throw CancellationException("更新检查已取消")
                val window = budget.beginAttempt(apiNodes.size + index) ?: continue
                val latestUrl = urlRewriter(officialUrls.webLatestReleaseUrl, node) ?: continue
                try {
                    val latestJson =
                        redirects.fetchText(
                            client = metadataClient,
                            initialUrl = latestUrl,
                            node = node,
                            acceptHeader = "application/json",
                            userAgent = userAgent,
                            requireJsonContentType = true,
                            handle = handle,
                            window = window,
                        )
                    val tag = releaseParser.parseWebLatestTag(latestJson)
                    val officialExpanded = officialUrls.expandedAssetsUrl(tag) ?: throw IOException("非法版本标签：$tag")
                    val expandedUrl = urlRewriter(officialExpanded, node) ?: throw IOException("镜像地址非法")
                    val expandedHtml =
                        redirects.fetchText(
                            client = metadataClient,
                            initialUrl = expandedUrl,
                            node = node,
                            acceptHeader = "text/html,application/xhtml+xml",
                            userAgent = userAgent,
                            requireJsonContentType = false,
                            handle = handle,
                            window = window,
                        )
                    val release = releaseParser.parseExpandedAssetsHtml(tag, expandedHtml)
                    SafeRedirectExecutor.requireRemainingNanos(window)
                    scheduler.recordSuccess(node, RequestPurpose.WEB_FALLBACK)
                    return ReleaseFetchOutcome(listOf(release), node)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (handle.isCancelled) throw CancellationException("更新检查已取消")
                    scheduler.recordFailure(node)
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
    override fun downloadApk(
        asset: UpdateAsset,
        partFile: File,
        mode: MirrorMode,
        customMirrorPrefix: String?,
        userAgent: String,
        handle: UpdateCallHandle,
        excludedNodeIds: Set<String>,
        onNodeSelected: (MirrorNode) -> Unit,
        onProgress: (downloadedBytes: Long, totalBytes: Long, bytesPerSec: Long?) -> Unit,
    ): DownloadOutcome {
        val candidates =
            scheduler.candidates(
                RequestPurpose.APK_DOWNLOAD,
                mode,
                customMirrorPrefix,
                excludedNodeIds,
            )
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
                scheduler.recordSuccess(node, RequestPurpose.APK_DOWNLOAD)
                return DownloadOutcome(partFile, total, node)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (handle.isCancelled) throw CancellationException("下载已取消")
                scheduler.recordFailure(node)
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
            if ((expectedSize > 0L && existingLen > expectedSize) || existingLen > MAX_UPDATE_APK_BYTES) {
                partFile.delete()
                existingLen = 0L
            }

            val extraHeaders =
                if (existingLen > 0L) {
                    mapOf("Range" to "bytes=$existingLen-")
                } else {
                    emptyMap()
                }
            redirects
                .execute(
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
                        val range = ContentRange.parse(response.header("Content-Range"))
                        if (range != null &&
                            range.start == existingLen &&
                            (expectedSize <= 0L || range.total == null || range.total == expectedSize)
                        ) {
                            appendMode = true
                            startOffset = existingLen
                            resolvedTotal =
                                when {
                                    range.total != null -> requireNotNull(range.total)
                                    expectedSize > 0L -> expectedSize
                                    response.body.contentLength() >= 0L -> existingLen + response.body.contentLength()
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
                    if (resolvedTotal > MAX_UPDATE_APK_BYTES) {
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
                if (written + n > MAX_UPDATE_APK_BYTES) {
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

    companion object {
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

        fun defaultClient(): OkHttpClient = HttpClients.shared()
    }
}
