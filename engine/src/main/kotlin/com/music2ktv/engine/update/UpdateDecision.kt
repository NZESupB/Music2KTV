package com.music2ktv.engine.update

/**
 * 更新检查纯决策入口：整合草稿/预发布过滤、语义版本对比、已忽略版本过滤与 ABI 自动匹配。
 */
object UpdateDecision {
    /**
     * @param releases 解析后的 Release 列表
     * @param currentVersion 当前已安装版本
     * @param currentVersionCode 当前已安装 `versionCode`
     * @param supportedAbis 设备支持的 ABI 优先级列表
     * @param includePrerelease 是否接受预发布版（默认 false；即使为 false，当前安装的 rc 仍可平滑升到正式版）
     * @param ignoredTag 用户点击「忽略此版本」记录的 tagName
     * @param manualCheck 手动检查时忽略 [ignoredTag]，始终提示可用更新
     */
    fun evaluate(
        releases: List<UpdateRelease>,
        currentVersion: AppVersion,
        currentVersionCode: Long,
        supportedAbis: List<String>,
        isAllowedDownloadUrl: (String) -> Boolean,
        includePrerelease: Boolean = false,
        ignoredTag: String? = null,
        manualCheck: Boolean = false,
    ): UpdateCheckResult {
        val eligible =
            releases.filter { release ->
                if (release.draft) return@filter false
                if (!includePrerelease && (release.prerelease || release.version.prerelease != null)) {
                    return@filter false
                }
                true
            }
        val candidate =
            eligible.maxWithOrNull(
                compareBy<UpdateRelease> { it.version }.thenBy { it.hintedVersionCode ?: -1L },
            ) ?: return UpdateCheckResult.UpToDate

        if (!candidate.version.isNewerThan(currentVersion, candidate.hintedVersionCode, currentVersionCode)) {
            return UpdateCheckResult.UpToDate
        }
        if (!manualCheck && !ignoredTag.isNullOrBlank() && candidate.tagName == ignoredTag) {
            return UpdateCheckResult.Ignored(candidate)
        }
        return when (val match = AbiSelector.select(supportedAbis, candidate.assets, isAllowedDownloadUrl)) {
            is AbiMatchResult.Matched -> UpdateCheckResult.UpdateAvailable(candidate, match.asset, match.matchedAbi)
            is AbiMatchResult.Unsupported ->
                UpdateCheckResult.UnsupportedAbi(
                    release = candidate,
                    supportedAbis = match.supportedAbis,
                    availableAbis = match.availableAbis,
                )
        }
    }
}
