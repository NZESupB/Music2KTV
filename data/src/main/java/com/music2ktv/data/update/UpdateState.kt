package com.music2ktv.data.update

import com.music2ktv.engine.update.UpdateAsset
import com.music2ktv.engine.update.UpdateRelease
import java.io.File

enum class UpdateFailureStage {
    CHECK,
    DOWNLOAD,
    VERIFY,
    INSTALL,
}

sealed interface UpdateState {
    val hasUpdateBadge: Boolean
        get() =
            this is Available ||
                this is Downloading ||
                this is Verifying ||
                this is NeedsInstallPermission ||
                this is ReadyToInstall

    val isDialogState: Boolean get() = hasUpdateBadge || this is Failed

    val releaseOrNull: UpdateRelease?
        get() =
            when (this) {
                is Available -> release
                is Downloading -> release
                is Verifying -> release
                is ReadyToInstall -> release
                is NeedsInstallPermission -> release
                is Failed -> release
                else -> null
            }

    val assetOrNull: UpdateAsset?
        get() =
            when (this) {
                is Available -> asset
                is Downloading -> asset
                is Verifying -> asset
                is ReadyToInstall -> asset
                is NeedsInstallPermission -> asset
                is Failed -> asset
                else -> null
            }

    data object Idle : UpdateState

    data class Checking(
        val manual: Boolean,
    ) : UpdateState

    data class UpToDate(
        val checkedAtMs: Long,
        val manual: Boolean,
    ) : UpdateState

    data class Available(
        val release: UpdateRelease,
        val asset: UpdateAsset,
        val matchedAbi: String,
        val silentTriggered: Boolean,
    ) : UpdateState

    data class Downloading(
        val release: UpdateRelease,
        val asset: UpdateAsset,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val bytesPerSec: Long?,
        val activeMirrorLabel: String,
    ) : UpdateState {
        val downloadFraction: Float
            get() = if (totalBytes > 0L) (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f) else 0f
        val downloadPercent: Int get() = (downloadFraction * 100f).toInt()
    }

    data class Verifying(
        val release: UpdateRelease,
        val asset: UpdateAsset,
    ) : UpdateState

    data class ReadyToInstall(
        val release: UpdateRelease,
        val asset: UpdateAsset,
        val apkFile: File,
        val archiveVersionCode: Long,
        val verifiedByDigest: Boolean,
    ) : UpdateState

    data class NeedsInstallPermission(
        val release: UpdateRelease,
        val asset: UpdateAsset,
        val apkFile: File,
        val archiveVersionCode: Long,
        val verifiedByDigest: Boolean,
    ) : UpdateState

    data class Failed(
        val stage: UpdateFailureStage,
        val message: String,
        val retryable: Boolean,
        val release: UpdateRelease? = null,
        val asset: UpdateAsset? = null,
    ) : UpdateState
}
