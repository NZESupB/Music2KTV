package com.music2ktv.engine.update

/**
 * 按设备 [Build.SUPPORTED_ABIS] 优先级自动匹配最佳 APK 产物。
 *
 * 仅接受 `.apk` 后缀且通过官方仓库 URL 白名单校验的资产；找不到适配架构时显式返回 [AbiMatchResult.Unsupported]，
 * 绝不盲目下载错误架构的安装包。
 */
object AbiSelector {
    private const val UNIVERSAL = "universal"
    private val KNOWN_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86", UNIVERSAL)

    /** 从文件名中识别目标 ABI；非 `.apk` 或无法识别返回 null。 */
    fun extractAbi(assetName: String): String? {
        val lower = assetName.trim().lowercase()
        if (!lower.endsWith(".apk")) return null
        val stem = lower.removeSuffix(".apk")
        for (abi in KNOWN_ABIS) {
            if (stem.endsWith("-$abi") || stem.endsWith("_$abi") || stem == abi) {
                return abi
            }
        }
        return null
    }

    fun select(
        supportedAbis: List<String>,
        assets: List<UpdateAsset>,
        isAllowedDownloadUrl: (String) -> Boolean,
    ): AbiMatchResult {
        val normalizedSupported = supportedAbis.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.distinct()
        val validApks =
            assets
                .filter { it.name.endsWith(".apk", ignoreCase = true) && isAllowedDownloadUrl(it.downloadUrl) }
                .mapNotNull { asset ->
                    val abi = (asset.abi ?: extractAbi(asset.name))?.lowercase() ?: return@mapNotNull null
                    asset.copy(abi = abi)
                }
        for (abi in normalizedSupported) {
            val hit = validApks.firstOrNull { it.abi == abi }
            if (hit != null) return AbiMatchResult.Matched(hit, abi)
        }
        val universal = validApks.firstOrNull { it.abi == UNIVERSAL }
        if (universal != null) return AbiMatchResult.Matched(universal, UNIVERSAL)

        return AbiMatchResult.Unsupported(
            supportedAbis = normalizedSupported,
            availableAbis = validApks.mapNotNull { it.abi }.distinct(),
        )
    }
}
