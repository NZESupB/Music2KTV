package com.music2ktv.data.update

import com.music2ktv.data.settings.SettingsStore
import com.music2ktv.engine.update.AppVersion
import com.music2ktv.engine.update.UpdateCheckResult
import com.music2ktv.engine.update.UpdateDecision

internal class UpdateCheckCoordinator(
    private val client: UpdateDownloader,
    private val preferences: SettingsStore,
    private val currentVersionName: String,
    private val currentVersionCode: Long,
    private val supportedAbis: List<String>,
    private val clockMs: () -> Long,
    private val isAllowedDownloadUrl: (String) -> Boolean,
) {
    fun check(
        manual: Boolean,
        handle: UpdateCallHandle,
        publish: (UpdateState, requestDialog: Boolean) -> Unit,
    ) {
        val currentVersion = AppVersion.parse(currentVersionName) ?: AppVersion(0, 0, 0)
        val settings = preferences.state.value
        val outcome =
            client.fetchReleases(
                mode = settings.updateMirrorMode,
                customMirrorPrefix = settings.updateCustomMirror.takeIf { it.isNotBlank() },
                includePrerelease = false,
                userAgent = "Music2KTV/$currentVersionName",
                handle = handle,
            )
        handle.checkCancelled("更新检查已取消")
        val checkedAt = clockMs()
        preferences.lastUpdateCheckAt(checkedAt)
        when (
            val decision =
                UpdateDecision.evaluate(
                    releases = outcome.releases,
                    currentVersion = currentVersion,
                    currentVersionCode = currentVersionCode,
                    supportedAbis = supportedAbis,
                    isAllowedDownloadUrl = isAllowedDownloadUrl,
                    includePrerelease = false,
                    ignoredTag = settings.ignoredUpdateTag,
                    manualCheck = manual,
                )
        ) {
            UpdateCheckResult.UpToDate -> publish(UpdateState.UpToDate(checkedAt, manual), false)
            is UpdateCheckResult.Ignored -> publish(UpdateState.UpToDate(checkedAt, manual = false), false)
            is UpdateCheckResult.UnsupportedAbi -> {
                if (manual) {
                    val abisText = decision.supportedAbis.joinToString(", ").ifEmpty { "未知" }
                    publish(
                        UpdateState.Failed(
                            stage = UpdateFailureStage.CHECK,
                            message = "发现新版本 ${decision.release.tagName}，但当前设备架构（$abisText）暂无适配安装包",
                            retryable = false,
                            release = decision.release,
                        ),
                        true,
                    )
                } else {
                    publish(UpdateState.Idle, false)
                }
            }
            is UpdateCheckResult.UpdateAvailable -> {
                publish(UpdateState.Available(decision.release, decision.asset, decision.matchedAbi, !manual), true)
            }
        }
    }
}
