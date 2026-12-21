package com.music2ktv.data.update

import com.music2ktv.data.core.commitAtomically
import com.music2ktv.data.settings.SettingsStore
import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.UpdateAsset
import com.music2ktv.engine.update.UpdateRelease
import java.io.File

internal class UpdateDownloadCoordinator(
    private val client: UpdateDownloader,
    private val verifier: ApkSignatureVerifier,
    private val preferences: SettingsStore,
    private val packages: UpdatePackageStore,
    private val currentVersionName: String,
    private val currentVersionCode: Long,
) {
    fun downloadAndVerify(
        release: UpdateRelease,
        asset: UpdateAsset,
        forceDirect: Boolean,
        handle: UpdateCallHandle,
        publish: (UpdateState) -> Unit,
        onMirrorSelected: (String) -> Unit,
    ) {
        handle.checkCancelled("下载已取消")
        packages.prepare(asset)
        val finalFile = packages.finalFile(asset)
        val partFile = packages.partFile(asset)
        if (finalFile.exists()) {
            publish(UpdateState.Verifying(release, asset))
            when (val cachedCheck = verifier.verify(finalFile, asset.sizeBytes, asset.sha256, currentVersionCode)) {
                is ApkVerifyResult.Verified -> {
                    publish(readyState(release, asset, finalFile, cachedCheck))
                    return
                }
                else -> finalFile.delete()
            }
        }

        val settings = preferences.state.value
        val effectiveMode = if (forceDirect) MirrorMode.DIRECT_ONLY else settings.updateMirrorMode
        val customPrefix = settings.updateCustomMirror.takeIf { it.isNotBlank() }
        val excludedNodes = LinkedHashSet<String>()
        var verifyAttempt = 0
        while (verifyAttempt <= MAX_VERIFY_RETRY_SWITCHES) {
            handle.checkCancelled("下载已取消")
            var currentLabel = if (forceDirect) "GitHub 直连" else "加速节点"
            val outcome =
                client.downloadApk(
                    asset = asset,
                    partFile = partFile,
                    mode = effectiveMode,
                    customMirrorPrefix = customPrefix,
                    userAgent = "Music2KTV/$currentVersionName",
                    handle = handle,
                    excludedNodeIds = excludedNodes,
                    onNodeSelected = { node ->
                        currentLabel = node.label
                        onMirrorSelected(node.label)
                    },
                    onProgress = { downloaded, total, bytesPerSec ->
                        publish(UpdateState.Downloading(release, asset, downloaded, total, bytesPerSec, currentLabel))
                    },
                )
            handle.checkCancelled("下载已取消")
            publish(UpdateState.Verifying(release, asset))
            val check = verifier.verify(partFile, asset.sizeBytes, asset.sha256, currentVersionCode)
            handle.checkCancelled("下载已取消")
            when (check) {
                is ApkVerifyResult.Verified -> {
                    commitAtomically(partFile, finalFile, "无法提交更新文件")
                    publish(readyState(release, asset, finalFile, check))
                    return
                }
                is ApkVerifyResult.DigestOrFileCorrupted -> {
                    partFile.delete()
                    excludedNodes += outcome.node.id
                    verifyAttempt++
                    if (verifyAttempt > MAX_VERIFY_RETRY_SWITCHES || forceDirect) {
                        publish(UpdateState.Failed(UpdateFailureStage.VERIFY, check.reason, true, release, asset))
                        return
                    }
                }
                is ApkVerifyResult.IncompatiblePackage -> {
                    partFile.delete()
                    publish(UpdateState.Failed(UpdateFailureStage.VERIFY, check.reason, false, release, asset))
                    return
                }
            }
        }
    }

    private fun readyState(
        release: UpdateRelease,
        asset: UpdateAsset,
        apkFile: File,
        verified: ApkVerifyResult.Verified,
    ): UpdateState.ReadyToInstall =
        UpdateState.ReadyToInstall(release, asset, apkFile, verified.archiveVersionCode, verified.verifiedByDigest)

    companion object {
        private const val MAX_VERIFY_RETRY_SWITCHES = 2
    }
}
