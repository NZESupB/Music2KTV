package com.music2ktv.data.update

import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.MirrorNode
import com.music2ktv.engine.update.UpdateAsset
import com.music2ktv.engine.update.UpdateRelease
import kotlinx.coroutines.CancellationException
import okhttp3.Call
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

internal const val MAX_UPDATE_METADATA_BYTES = 1024 * 1024
internal const val MAX_UPDATE_APK_BYTES = 100L * 1024L * 1024L

internal data class ReleaseFetchOutcome(
    val releases: List<UpdateRelease>,
    val node: MirrorNode,
)

internal data class DownloadOutcome(
    val file: File,
    val totalBytes: Long,
    val node: MirrorNode,
)

internal interface UpdateDownloader {
    fun fetchReleases(
        mode: MirrorMode,
        customMirrorPrefix: String?,
        includePrerelease: Boolean,
        userAgent: String,
        handle: UpdateCallHandle = UpdateCallHandle(),
    ): ReleaseFetchOutcome

    fun downloadApk(
        asset: UpdateAsset,
        partFile: File,
        mode: MirrorMode,
        customMirrorPrefix: String?,
        userAgent: String,
        handle: UpdateCallHandle,
        excludedNodeIds: Set<String> = emptySet(),
        onNodeSelected: (MirrorNode) -> Unit = {},
        onProgress: (downloadedBytes: Long, totalBytes: Long, bytesPerSec: Long?) -> Unit = { _, _, _ -> },
    ): DownloadOutcome
}

internal class UpdateCallHandle {
    private val cancelled = AtomicBoolean(false)
    private val activeCall = AtomicReference<Call?>(null)

    val isCancelled: Boolean get() = cancelled.get()

    fun attach(call: Call) {
        activeCall.set(call)
        if (cancelled.get()) call.cancel()
    }

    fun detach(call: Call) {
        activeCall.compareAndSet(call, null)
    }

    fun cancel() {
        cancelled.set(true)
        activeCall.get()?.cancel()
    }

    fun checkCancelled(message: String) {
        if (isCancelled) throw CancellationException(message)
    }
}
