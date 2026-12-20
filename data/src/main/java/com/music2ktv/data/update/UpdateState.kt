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
    ) : UpdateState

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
