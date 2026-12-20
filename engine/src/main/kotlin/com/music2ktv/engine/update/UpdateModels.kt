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
