package com.music2ktv.engine.update

/** 更新加速线路模式（持久化于 Preferences）。 */
enum class MirrorMode {
    /** 默认：中国大陆多节点镜像优先，失败自动轮询并回退 GitHub 官方直连。 */
    AUTO,

    /** 仅直连 GitHub 官方接口与下载源。 */
    DIRECT_ONLY,

    /** 优先使用用户配置的自定义 HTTPS 镜像前缀，失败后按 AUTO 链路降级回退。 */
    CUSTOM,
    ;

    companion object {
        fun parse(raw: String?): MirrorMode = entries.firstOrNull { it.name == raw } ?: AUTO
    }
}

/** 候选请求用途，用于按节点能力标签过滤与排序。 */
enum class RequestPurpose {
    /** GitHub REST API 元数据查询。 */
    API_METADATA,

    /** Web Release JSON + expanded_assets 兜底查询。 */
    WEB_FALLBACK,

    /** Release APK 流式下载。 */
    APK_DOWNLOAD,
}

/** 镜像加速节点定义；[prefix] 为 null 表示直连 GitHub 官方。 */
data class MirrorNode(
    val id: String,
    val label: String,
    val prefix: String?,
    val supportsApi: Boolean,
    val supportsWebRelease: Boolean,
    val supportsDownload: Boolean,
) {
    val isDirect: Boolean get() = prefix == null

    fun supports(purpose: RequestPurpose): Boolean =
        when (purpose) {
            RequestPurpose.API_METADATA -> supportsApi
            RequestPurpose.WEB_FALLBACK -> supportsWebRelease
            RequestPurpose.APK_DOWNLOAD -> supportsDownload
        }
}

/** 实测验证的跨运营方中国大陆镜像矩阵 + 官方直连回退。 */
object MirrorCatalog {
    val EDGEONE =
        MirrorNode(
            id = "edgeone-gh-proxy",
            label = "加速节点 1（EdgeOne）",
            prefix = "https://edgeone.gh-proxy.org/",
            supportsApi = true,
            supportsWebRelease = false,
            supportsDownload = true,
        )

    val HK_GH_PROXY =
        MirrorNode(
            id = "hk-gh-proxy",
            label = "加速节点 2（香港）",
            prefix = "https://hk.gh-proxy.org/",
            supportsApi = true,
            supportsWebRelease = false,
            supportsDownload = true,
        )

    val V6_GH_PROXY =
        MirrorNode(
            id = "v6-gh-proxy",
            label = "加速节点 3（备用集群）",
            prefix = "https://v6.gh-proxy.com/",
            supportsApi = true,
            supportsWebRelease = false,
            supportsDownload = true,
        )

    val GHFAST =
        MirrorNode(
            id = "ghfast",
            label = "加速节点 4（GHFast）",
            prefix = "https://ghfast.top/",
            supportsApi = false,
            supportsWebRelease = true,
            supportsDownload = true,
        )

    val GH_PROXY_MAIN =
        MirrorNode(
            id = "gh-proxy-main",
            label = "加速节点 5（主节点）",
            prefix = "https://gh-proxy.org/",
            supportsApi = true,
            supportsWebRelease = false,
            supportsDownload = true,
        )

    val DIRECT =
        MirrorNode(
            id = "direct",
            label = "GitHub 直连",
            prefix = null,
            supportsApi = true,
            supportsWebRelease = true,
            supportsDownload = true,
        )

    /** 元数据主协议优先级顺序。 */
    val apiPriorityNodes: List<MirrorNode> =
        listOf(EDGEONE, HK_GH_PROXY, V6_GH_PROXY, GH_PROXY_MAIN, DIRECT)

    /** Web Release 兜底优先级顺序（独立运营方 ghfast + 直连）。 */
    val webFallbackNodes: List<MirrorNode> =
        listOf(GHFAST, DIRECT)

    /** APK 下载优先级顺序（按实测吞吐与跨运营方冗余排序）。 */
    val downloadPriorityNodes: List<MirrorNode> =
        listOf(HK_GH_PROXY, EDGEONE, GHFAST, V6_GH_PROXY, GH_PROXY_MAIN, DIRECT)

    fun customNode(normalizedPrefix: String): MirrorNode =
        MirrorNode(
            id = CUSTOM_NODE_ID,
            label = "自定义镜像",
            prefix = normalizedPrefix,
            supportsApi = true,
            supportsWebRelease = true,
            supportsDownload = true,
        )

    const val CUSTOM_NODE_ID = "custom"
}

/** Release 单个安装包资产元数据。 */
data class UpdateAsset(
    val name: String,
    val downloadUrl: String,
    val sizeBytes: Long,
    val sha256: String? = null,
    val abi: String? = null,
)

/** 解析后的 GitHub Release 领域模型。 */
data class UpdateRelease(
    val tagName: String,
    val version: AppVersion,
    val title: String,
    val body: String,
    val htmlUrl: String? = null,
    val publishedAt: String? = null,
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val hintedVersionCode: Long? = null,
    val assets: List<UpdateAsset> = emptyList(),
)

/** 设备 ABI 与 Release APK 资产的匹配结果。 */
sealed interface AbiMatchResult {
    data class Matched(
        val asset: UpdateAsset,
        val matchedAbi: String,
    ) : AbiMatchResult

    data class Unsupported(
        val supportedAbis: List<String>,
        val availableAbis: List<String>,
    ) : AbiMatchResult
}

/** 更新检查决策结果（纯逻辑输出）。 */
sealed interface UpdateCheckResult {
    data object UpToDate : UpdateCheckResult

    data class UpdateAvailable(
        val release: UpdateRelease,
        val asset: UpdateAsset,
        val matchedAbi: String,
    ) : UpdateCheckResult

    data class Ignored(
        val release: UpdateRelease,
    ) : UpdateCheckResult

    data class UnsupportedAbi(
        val release: UpdateRelease,
        val supportedAbis: List<String>,
        val availableAbis: List<String>,
    ) : UpdateCheckResult
}
