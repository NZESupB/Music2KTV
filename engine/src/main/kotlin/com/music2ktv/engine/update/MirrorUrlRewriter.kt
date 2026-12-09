package com.music2ktv.engine.update

import java.net.URI

/**
 * 官方仓库 URL 白名单校验、自定义 HTTPS 镜像规范化与多节点候选序列生成器。
 *
 * 安全红线：
 * 1. 所有原始目标 URL 必须精确命中 `NZESupB/Music2KTV` 官方路径，显式拒绝 `user@host`、`..`、非 HTTPS 及第三方仓库；
 * 2. 自定义镜像前缀必须为合法 `https://` URL，禁止查询参数、fragment、凭据与控制字符。
 */
object MirrorUrlRewriter {
    const val REPO_OWNER = "NZESupB"
    const val REPO_NAME = "Music2KTV"

    const val API_RELEASES_URL = "https://api.github.com/repos/$REPO_OWNER/$REPO_NAME/releases?per_page=10"
    const val WEB_LATEST_RELEASE_URL = "https://github.com/$REPO_OWNER/$REPO_NAME/releases/latest"

    private const val API_HOST = "api.github.com"
    private const val WEB_HOST = "github.com"
    private val OFFICIAL_ASSET_CDN_HOSTS =
        setOf(
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com",
        )
    private val VALID_TAG_REGEX = Regex("""^[A-Za-z0-9._+-]{1,64}$""")

    /** 构造官方 `expanded_assets/<tag>` 兜底 URL；非法 tag 返回 null。 */
    fun expandedAssetsUrl(tagName: String): String? {
        val trimmed = tagName.trim()
        if (!VALID_TAG_REGEX.matches(trimmed) || trimmed.contains("..")) return null
        return "https://github.com/$REPO_OWNER/$REPO_NAME/releases/expanded_assets/$trimmed"
    }

    /** 构造官方 Release 资产下载 URL；非法 tag 或文件名返回 null。 */
    fun officialDownloadUrl(
        tagName: String,
        fileName: String,
    ): String? {
        val tag = tagName.trim()
        val file = fileName.trim()
        if (!VALID_TAG_REGEX.matches(tag) || tag.contains("..")) return null
        if (file.isEmpty() || file.contains('/') || file.contains('\\') || file.contains("..") || file.any { it.isWhitespace() }) {
            return null
        }
        return "https://github.com/$REPO_OWNER/$REPO_NAME/releases/download/$tag/$file"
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
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return false
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        if (uri.rawUserInfo != null || uri.rawFragment != null) return false
        if (uri.port != -1 && uri.port != 443) return false
        val host = uri.host?.lowercase() ?: return false
        val rawPath = uri.rawPath ?: return false
        if (hasPathTraversal(rawPath)) return false

        val expectedApiPrefix = "/repos/${REPO_OWNER.lowercase()}/${REPO_NAME.lowercase()}/"
        val expectedWebPrefix = "/${REPO_OWNER.lowercase()}/${REPO_NAME.lowercase()}/releases/"
        val normalizedPath = rawPath.lowercase()
        return when (host) {
            API_HOST -> normalizedPath.startsWith(expectedApiPrefix)
            WEB_HOST -> normalizedPath.startsWith(expectedWebPrefix)
            else -> allowAssetRedirectHosts && host in OFFICIAL_ASSET_CDN_HOSTS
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
        val targetUri = runCatching { URI(redirectUrl.trim()) }.getOrNull() ?: return false
        if (!targetUri.scheme.equals("https", ignoreCase = true)) return false
        if (targetUri.rawUserInfo != null || hasControlOrWhitespace(redirectUrl)) return false
        val targetPath = targetUri.rawPath ?: return false
        if (hasPathTraversal(targetPath)) return false
        return targetUri.host.equals(mirrorUri.host, ignoreCase = true) &&
            effectiveHttpsPort(targetUri) == effectiveHttpsPort(mirrorUri)
    }

    /**
     * 规范化用户输入的自定义镜像前缀：
     * - 必须为合法 `https://` URL；
     * - 禁止 userinfo (`user@host`)、query (`?`)、fragment (`#`)、路径穿越 (`..`) 与空白/控制字符；
     * - 自动补齐尾部 `/`。不合法返回 null。
     */
    fun normalizeCustomMirrorPrefix(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || hasControlOrWhitespace(trimmed)) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        if (uri.rawUserInfo != null || uri.rawQuery != null || uri.rawFragment != null) return null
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
        if (mode == MirrorMode.DIRECT_ONLY) return listOf(MirrorCatalog.DIRECT)

        val baseOrder =
            when (purpose) {
                RequestPurpose.API_METADATA -> MirrorCatalog.apiPriorityNodes
                RequestPurpose.WEB_FALLBACK -> MirrorCatalog.webFallbackNodes
                RequestPurpose.APK_DOWNLOAD -> MirrorCatalog.downloadPriorityNodes
            }
        val custom =
            if (mode == MirrorMode.CUSTOM) {
                customMirrorPrefix?.let(::normalizeCustomMirrorPrefix)?.let(MirrorCatalog::customNode)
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

    private fun hasControlOrWhitespace(s: String): Boolean = s.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7F }

    private fun hasPathTraversal(rawPath: String): Boolean {
        val decodedLike = rawPath.replace("%2e", ".", ignoreCase = true)
        return decodedLike.split('/').any { it == ".." }
    }

    private fun effectiveHttpsPort(uri: URI): Int = if (uri.port == -1) 443 else uri.port
}
