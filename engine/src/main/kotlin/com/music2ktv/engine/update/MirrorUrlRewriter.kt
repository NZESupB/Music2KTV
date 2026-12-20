package com.music2ktv.engine.update

import java.net.URI

/**
 * 官方仓库 URL 白名单校验、自定义 HTTPS 镜像规范化与多节点候选序列生成器。
 *
 * 安全红线：
 * 1. 所有原始目标 URL 必须精确命中配置的官方仓库路径，显式拒绝 `user@host`、`..`、非 HTTPS 及第三方仓库；
 * 2. 自定义镜像前缀必须为合法 `https://` URL，禁止查询参数、fragment、凭据与控制字符。
 */
class MirrorUrlRewriter(
    val config: MirrorConfig,
) {
    private val repositoryPath = "${config.repositoryOwner}/${config.repositoryName}"
    val apiReleasesUrl = "https://api.github.com/repos/$repositoryPath/releases?per_page=10"
    val webLatestReleaseUrl = "https://github.com/$repositoryPath/releases/latest"

    private val apiHost = "api.github.com"
    private val webHost = "github.com"
    private val officialAssetCdnHosts =
        setOf(
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
    private val validTagRegex = Regex("""^[A-Za-z0-9._+-]{1,64}$""")

    /** 构造官方 `expanded_assets/<tag>` 兜底 URL；非法 tag 返回 null。 */
    fun expandedAssetsUrl(tagName: String): String? {
        val trimmed = tagName.trim()
        if (!isValidTag(trimmed)) return null
        return "https://github.com/$repositoryPath/releases/expanded_assets/$trimmed"
    }

    /** 构造官方 Release 资产下载 URL；非法 tag 或文件名返回 null。 */
    fun officialDownloadUrl(
        tagName: String,
        fileName: String,
    ): String? {
        val tag = tagName.trim()
        val file = fileName.trim()
        if (!isValidTag(tag)) return null
        if (file.isEmpty() || file.contains('/') || file.contains('\\') || file.contains("..") || file.any { it.isWhitespace() }) {
            return null
        }
        return "https://github.com/$repositoryPath/releases/download/$tag/$file"
    }

    /**
     * 校验 URL 是否属于官方仓库允许集合。
     *
     * @param allowAssetRedirectHosts 为 true 时放行 GitHub 官方资产 CDN（仅用于下载重定向目标校验）。
     */
    fun isAllowedOfficialUrl(
        rawUrl: String,
        allowAssetRedirectHosts: Boolean = false,
    ): Boolean {
        val uri = parseSafeHttpsUri(rawUrl) ?: return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase() ?: return false
        val rawPath = uri.rawPath ?: return false

        val expectedApiPrefix = "/repos/${repositoryPath.lowercase()}/"
        val expectedWebPrefix = "/${repositoryPath.lowercase()}/releases/"
        val normalizedPath = rawPath.lowercase()
        return when (host) {
            apiHost -> normalizedPath.startsWith(expectedApiPrefix)
            webHost -> normalizedPath.startsWith(expectedWebPrefix)
            else -> allowAssetRedirectHosts && host in officialAssetCdnHosts
        }
    }

    /**
     * 校验重定向目标 URL 是否安全（允许 HTTPS 官方仓库/资产 CDN 或当前镜像节点同源重定向，严禁降级 HTTP 或跳往未知第三方域）。
     */
    fun isAllowedRedirectUrl(
        redirectUrl: String,
        activeNode: MirrorNode,
    ): Boolean {
        if (isAllowedOfficialUrl(redirectUrl, allowAssetRedirectHosts = true)) return true
        val prefix = activeNode.prefix ?: return false
        val normalized = normalizeCustomMirrorPrefix(prefix) ?: return false
        val mirrorUri = runCatching { URI(normalized) }.getOrNull() ?: return false
        val targetUri = parseSafeHttpsUri(redirectUrl) ?: return false
        return targetUri.host.equals(mirrorUri.host, ignoreCase = true) &&
            effectiveHttpsPort(targetUri) == effectiveHttpsPort(mirrorUri)
    }

    /** 将通过白名单校验的官方目标 URL 改写为指定镜像节点地址；非法目标返回 null。 */
    fun rewrite(
        targetUrl: String,
        node: MirrorNode,
    ): String? {
        if (!isAllowedOfficialUrl(targetUrl, allowAssetRedirectHosts = false)) return null
        val prefix = node.prefix ?: return targetUrl
        val normalizedPrefix = normalizeCustomMirrorPrefix(prefix) ?: return null
        return normalizedPrefix + targetUrl
    }

    /**
     * 生成按健康状态与策略排好序的候选节点列表：
     * - `DIRECT_ONLY`：仅返回 GitHub 直连；
     * - `CUSTOM`：合法自定义镜像置顶，其后按 `AUTO` 链路降级；
     * - `AUTO`：优先进程内最近成功节点（sticky），其次健康内置节点，最后冷却中节点兜底。
     */
    fun candidateNodes(
        purpose: RequestPurpose,
        mode: MirrorMode,
        customMirrorPrefix: String? = null,
        stickyNodeId: String? = null,
        cooledDownNodeIds: Set<String> = emptySet(),
    ): List<MirrorNode> {
        if (mode == MirrorMode.DIRECT_ONLY) return listOf(config.directNode)

        val baseOrder =
            when (purpose) {
                RequestPurpose.API_METADATA -> config.apiPriorityNodes
                RequestPurpose.WEB_FALLBACK -> config.webFallbackNodes
                RequestPurpose.APK_DOWNLOAD -> config.downloadPriorityNodes
            }
        val custom =
            if (mode == MirrorMode.CUSTOM) {
                customMirrorPrefix?.let(::normalizeCustomMirrorPrefix)?.let { prefix ->
                    MirrorNode("custom", config.customNodeLabel, prefix, true, true, true)
                }
            } else {
                null
            }
        val pool =
            buildList {
                if (custom != null) add(custom)
                addAll(baseOrder.filter { it.supports(purpose) })
            }

        val healthy = mutableListOf<MirrorNode>()
        val cooled = mutableListOf<MirrorNode>()
        for (node in pool) {
            if (node.id in cooledDownNodeIds) cooled += node else healthy += node
        }
        // 自定义节点在 CUSTOM 模式下始终排首位；其余场景若 sticky 节点健康则前置复用
        if (custom == null && stickyNodeId != null) {
            val idx = healthy.indexOfFirst { it.id == stickyNodeId }
            if (idx > 0) {
                val winner = healthy.removeAt(idx)
                healthy.add(0, winner)
            }
        }
        return healthy + cooled
    }

    private fun isValidTag(tag: String): Boolean = validTagRegex.matches(tag) && !tag.contains("..")

    companion object {
        fun normalizeCustomMirrorPrefix(raw: String): String? {
            val uri = parseSafeHttpsUri(raw) ?: return null
            val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
            if (uri.rawQuery != null) return null
            val path = uri.rawPath.orEmpty()
            if (hasPathTraversal(path)) return null
            if (uri.port != -1 && uri.port !in 1..65535) return null
            val portSuffix = if (uri.port != -1 && uri.port != 443) ":${uri.port}" else ""
            val cleanPath =
                when {
                    path.isEmpty() || path == "/" -> "/"
                    path.endsWith("/") -> path
                    else -> "$path/"
                }
            return "https://${host.lowercase()}$portSuffix$cleanPath"
        }

        private fun hasControlOrWhitespace(text: String): Boolean = text.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }

        private fun parseSafeHttpsUri(raw: String): URI? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return null
            val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
            if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrEmpty()) return null
            if (uri.rawUserInfo != null || uri.rawFragment != null || hasPathTraversal(uri.rawPath.orEmpty())) return null
            return uri
        }

        private fun hasPathTraversal(rawPath: String): Boolean {
            val decodedLike = rawPath.replace("%2e", ".", ignoreCase = true)
            return decodedLike.split('/').any { it == ".." }
        }

        private fun effectiveHttpsPort(uri: URI): Int = if (uri.port == -1) 443 else uri.port
    }
}
