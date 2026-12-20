package com.music2ktv.data.update

import android.content.Context
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.music2ktv.data.core.HttpClients
import com.music2ktv.data.core.commitAtomically
import com.music2ktv.data.settings.Preferences
import com.music2ktv.engine.update.AppVersion
import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.UpdateAsset
import com.music2ktv.engine.update.UpdateCheckResult
import com.music2ktv.engine.update.UpdateDecision
import com.music2ktv.engine.update.UpdateRelease
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File
import java.io.IOException

/** 更新失败阶段，供界面展示精确提示与重试策略。 */
enum class UpdateFailureStage {
    CHECK,
    DOWNLOAD,
    VERIFY,
    INSTALL,
}

/** 自动更新全生命周期状态机。 */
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

/**
 * 应用内自动更新管理器：协调版本检测、12 小时静默节流、多镜像下载/校验、私有缓存清理与安装权限续装。
 *
 * 全部网络与文件校验在 [ioDispatcher] 执行；采用 single-flight 保证同时至多一个检查或下载任务运行。
 */
class UpdateManager internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val preferences: Preferences,
    private val client: UpdateClient = UpdateClient(),
    private val verifier: ApkVerifier = ApkVerifier(context),
    private val installer: ApkInstaller = ApkInstaller(context),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    installedVersionOverride: Pair<String, Long>? = null,
    supportedAbisOverride: List<String>? = null,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        preferences: Preferences,
        sharedClient: OkHttpClient = HttpClients.shared(),
    ) : this(
        context = context,
        scope = scope,
        preferences = preferences,
        client = UpdateClient(sharedClient),
    )

    private val appContext = context.applicationContext
    private val lock = Any()

    private class Operation(
        val release: UpdateRelease? = null,
        val asset: UpdateAsset? = null,
    ) {
        val handle = UpdateCallHandle()
        lateinit var job: Job
        var retryAfterDrain: Boolean? = null
        var allowDialog = true
    }

    private var activeOperation: Operation? = null
    private var pendingPermissionInstall: UpdateState.NeedsInstallPermission? = null

    val currentVersionName: String
    val currentVersionCode: Long
    val supportedAbis: List<String>

    init {
        val (verName, verCode) = installedVersionOverride ?: readInstalledVersion(appContext)
        currentVersionName = verName
        currentVersionCode = verCode
        supportedAbis = supportedAbisOverride ?: Build.SUPPORTED_ABIS.toList()
    }

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** 是否应自动弹出更新弹窗（静默发现新版时置 true，关闭/忽略/后台下载时置 false；演唱页由 AppShell 延后展示）。 */
    private val _dialogRequested = MutableStateFlow(false)
    val dialogRequested: StateFlow<Boolean> = _dialogRequested.asStateFlow()

    fun openDialog() {
        synchronized(lock) {
            _dialogRequested.value = true
        }
    }

    fun dismissDialog() {
        synchronized(lock) {
            _dialogRequested.value = false
            pendingPermissionInstall = null
            activeOperation?.allowDialog = false
        }
    }

    /** 冷启动调用：清理已安装旧版 APK、损坏包与超过 72h 的残留 `.part` 文件。 */
    fun cleanupUpdatesDirAsync() {
        scope.launch(ioDispatcher) {
            runCatching { cleanupUpdatesDir() }
        }
    }

    internal fun cleanupUpdatesDir() {
        val dir = updatesDir()
        if (!dir.exists() || !dir.isDirectory) return
        val now = clockMs()
        dir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            when {
                file.name.endsWith(PART_SUFFIX) -> {
                    if (now - file.lastModified() >= STALE_PART_TTL_MS) {
                        file.delete()
                    }
                }
                file.name.endsWith(".apk") -> {
                    val code = verifier.readArchiveVersionCode(file)
                    if (code == null || code <= currentVersionCode) {
                        file.delete()
                    }
                }
            }
        }
    }

    /**
     * 检查新版本。
     *
     * @param manual false 为启动静默检查（遵循开关与 12h 节流，失败/无新版不打扰）；true 为设置页手动检查。
     */
    fun checkForUpdates(manual: Boolean) {
        val settings = preferences.state.value
        val now = clockMs()
        if (!manual) {
            if (!settings.autoCheckUpdate) return
            if (settings.lastUpdateCheckAtMs > 0L && now - settings.lastUpdateCheckAtMs < AUTO_CHECK_INTERVAL_MS) {
                return
            }
        }
        synchronized(lock) {
            if (activeOperation != null) {
                if (manual) _dialogRequested.value = _state.value !is UpdateState.Checking
                return
            }
            val current = _state.value
            if (!manual &&
                (
                    current is UpdateState.Downloading ||
                        current is UpdateState.Verifying ||
                        current is UpdateState.ReadyToInstall ||
                        current is UpdateState.NeedsInstallPermission
                )
            ) {
                return
            }
            pendingPermissionInstall = null
            val operation = Operation()
            _state.value = UpdateState.Checking(manual = manual)
            launchOperation(operation) {
                try {
                    runCheck(manual, operation)
                } catch (_: CancellationException) {
                    publish(operation, UpdateState.Idle)
                } catch (e: Exception) {
                    publish(
                        operation,
                        if (manual) {
                            UpdateState.Failed(
                                stage = UpdateFailureStage.CHECK,
                                message = e.message ?: "检查更新失败，请稍后重试",
                                retryable = true,
                            )
                        } else {
                            UpdateState.Idle
                        },
                        requestDialog = manual,
                    )
                }
            }
        }
    }

    /** 持有准入权直到协程真正退出；取消后的清理及排队重试也归此 owner。 */
    private fun launchOperation(
        operation: Operation,
        block: () -> Unit,
    ) {
        activeOperation = operation
        operation.job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) { block() }
        operation.job.invokeOnCompletion {
            synchronized(lock) {
                if (activeOperation !== operation) return@invokeOnCompletion
                var retry = operation.retryAfterDrain
                if (operation.handle.isCancelled && operation.release != null && operation.asset != null) {
                    val part = File(updatesDir(), "${sanitizeFileName(operation.asset.name)}$PART_SUFFIX")
                    try {
                        if (part.exists() && !part.delete()) throw IOException("无法删除取消下载的临时安装包")
                        val abi = operation.asset.abi ?: supportedAbis.firstOrNull().orEmpty()
                        _state.value = UpdateState.Available(operation.release, operation.asset, abi, silentTriggered = false)
                    } catch (e: Exception) {
                        retry = null
                        _state.value =
                            UpdateState.Failed(
                                UpdateFailureStage.DOWNLOAD,
                                e.message ?: "取消下载清理失败",
                                retryable = true,
                                release = operation.release,
                                asset = operation.asset,
                            )
                    }
                }
                activeOperation = null
                retry?.let { startDownload(it) }
            }
        }
        operation.job.start()
    }

    private fun publish(
        operation: Operation,
        state: UpdateState,
        requestDialog: Boolean = false,
    ) {
        synchronized(lock) {
            if (activeOperation !== operation || operation.handle.isCancelled) return
            _state.value = state
            if (requestDialog && operation.allowDialog) _dialogRequested.value = true
        }
    }

    private fun runCheck(
        manual: Boolean,
        operation: Operation,
    ) {
        val currentVersion = AppVersion.parse(currentVersionName) ?: AppVersion(0, 0, 0)
        val settings = preferences.state.value
        val outcome =
            client.fetchReleases(
                mode = settings.updateMirrorMode,
                customMirrorPrefix = settings.updateCustomMirror.takeIf { it.isNotBlank() },
                includePrerelease = false,
                userAgent = "Music2KTV/$currentVersionName",
                handle = operation.handle,
            )
        if (operation.handle.isCancelled) throw CancellationException("更新检查已取消")
        val checkedAt = clockMs()
        preferences.lastUpdateCheckAt(checkedAt)

        when (
            val decision =
                UpdateDecision.evaluate(
                    releases = outcome.releases,
                    currentVersion = currentVersion,
                    currentVersionCode = currentVersionCode,
                    supportedAbis = supportedAbis,
                    includePrerelease = false,
                    ignoredTag = settings.ignoredUpdateTag,
                    manualCheck = manual,
                )
        ) {
            UpdateCheckResult.UpToDate -> {
                publish(operation, UpdateState.UpToDate(checkedAtMs = checkedAt, manual = manual))
            }

            is UpdateCheckResult.Ignored -> {
                publish(operation, UpdateState.UpToDate(checkedAtMs = checkedAt, manual = false))
            }

            is UpdateCheckResult.UnsupportedAbi -> {
                if (manual) {
                    val abisText = decision.supportedAbis.joinToString(", ").ifEmpty { "未知" }
                    publish(
                        operation,
                        UpdateState.Failed(
                            stage = UpdateFailureStage.CHECK,
                            message = "发现新版本 ${decision.release.tagName}，但当前设备架构（$abisText）暂无适配安装包",
                            retryable = false,
                            release = decision.release,
                        ),
                        requestDialog = true,
                    )
                } else {
                    publish(operation, UpdateState.Idle)
                }
            }

            is UpdateCheckResult.UpdateAvailable -> {
                publish(
                    operation,
                    UpdateState.Available(
                        release = decision.release,
                        asset = decision.asset,
                        matchedAbi = decision.matchedAbi,
                        silentTriggered = !manual,
                    ),
                    requestDialog = true,
                )
            }
        }
    }

    /** 开始或重试下载当前发现的新版本安装包；[forceDirect] 为 true 时强制使用 GitHub 直连。 */
    fun startDownload(forceDirect: Boolean = false) {
        synchronized(lock) {
            val active = activeOperation
            if (active != null) {
                if (active.handle.isCancelled || _state.value is UpdateState.Available || _state.value is UpdateState.Failed) {
                    active.retryAfterDrain = forceDirect
                }
                return
            }
            val (release, asset) =
                when (val s = _state.value) {
                    is UpdateState.Available -> s.release to s.asset
                    is UpdateState.Failed -> if (s.release != null && s.asset != null) s.release to s.asset else return
                    is UpdateState.ReadyToInstall, is UpdateState.NeedsInstallPermission -> {
                        installReadyApk()
                        return
                    }
                    else -> return
                }
            pendingPermissionInstall = null
            val operation = Operation(release, asset)
            _state.value =
                UpdateState.Downloading(
                    release = release,
                    asset = asset,
                    downloadedBytes = 0L,
                    totalBytes = asset.sizeBytes,
                    bytesPerSec = null,
                    activeMirrorLabel = if (forceDirect) "GitHub 直连" else "正在连接加速节点…",
                )
            launchOperation(operation) {
                try {
                    runDownloadAndVerify(release, asset, forceDirect, operation)
                } catch (_: CancellationException) {
                    val abi = asset.abi ?: supportedAbis.firstOrNull().orEmpty()
                    publish(operation, UpdateState.Available(release, asset, abi, silentTriggered = false))
                } catch (e: Exception) {
                    publish(
                        operation,
                        UpdateState.Failed(
                            stage = UpdateFailureStage.DOWNLOAD,
                            message = e.message ?: "安装包下载失败，请稍后重试",
                            retryable = true,
                            release = release,
                            asset = asset,
                        ),
                    )
                }
            }
        }
    }

    private fun runDownloadAndVerify(
        release: UpdateRelease,
        asset: UpdateAsset,
        forceDirect: Boolean,
        operation: Operation,
    ) {
        val handle = operation.handle
        if (handle.isCancelled) throw CancellationException("下载已取消")
        val dir = updatesDir().apply { mkdirs() }
        val safeName = sanitizeFileName(asset.name)
        val finalFile = File(dir, safeName)
        val partFile = File(dir, "$safeName$PART_SUFFIX")

        // 清理其他版本的历史残留文件
        dir.listFiles()?.forEach { f ->
            if (f.isFile && f.name != finalFile.name && f.name != partFile.name) {
                f.delete()
            }
        }

        // 已有完整包仍需重新校验；完成后等待用户明确点击安装。
        if (finalFile.exists()) {
            publish(operation, UpdateState.Verifying(release, asset))
            when (val cachedCheck = verifier.verify(finalFile, asset.sizeBytes, asset.sha256, currentVersionCode)) {
                is ApkVerifyResult.Verified -> {
                    publishReady(operation, release, asset, finalFile, cachedCheck)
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
            if (handle.isCancelled) throw CancellationException("下载已取消")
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
                        synchronized(lock) {
                            val current = _state.value
                            if (current is UpdateState.Downloading) {
                                publish(operation, current.copy(activeMirrorLabel = node.label))
                            }
                        }
                    },
                    onProgress = { downloaded, total, bps ->
                        publish(
                            operation,
                            UpdateState.Downloading(
                                release = release,
                                asset = asset,
                                downloadedBytes = downloaded,
                                totalBytes = total,
                                bytesPerSec = bps,
                                activeMirrorLabel = currentLabel,
                            ),
                        )
                    },
                )

            if (handle.isCancelled) throw CancellationException("下载已取消")
            publish(operation, UpdateState.Verifying(release, asset))
            val check = verifier.verify(partFile, asset.sizeBytes, asset.sha256, currentVersionCode)
            if (handle.isCancelled) throw CancellationException("下载已取消")
            when (check) {
                is ApkVerifyResult.Verified -> {
                    commitAtomically(partFile, finalFile, "无法提交更新文件")
                    publishReady(operation, release, asset, finalFile, check)
                    return
                }

                is ApkVerifyResult.DigestOrFileCorrupted -> {
                    // 校验不通过：立刻删除坏包并拉黑该节点，自动切换下一镜像重下
                    partFile.delete()
                    excludedNodes += outcome.node.id
                    verifyAttempt++
                    if (verifyAttempt > MAX_VERIFY_RETRY_SWITCHES || forceDirect) {
                        publish(
                            operation,
                            UpdateState.Failed(
                                stage = UpdateFailureStage.VERIFY,
                                message = check.reason,
                                retryable = true,
                                release = release,
                                asset = asset,
                            ),
                        )
                        return
                    }
                }

                is ApkVerifyResult.IncompatiblePackage -> {
                    partFile.delete()
                    publish(
                        operation,
                        UpdateState.Failed(
                            stage = UpdateFailureStage.VERIFY,
                            message = check.reason,
                            retryable = false,
                            release = release,
                            asset = asset,
                        ),
                    )
                    return
                }
            }
        }
    }

    private fun publishReady(
        operation: Operation,
        release: UpdateRelease,
        asset: UpdateAsset,
        apkFile: File,
        verified: ApkVerifyResult.Verified,
    ) {
        publish(
            operation,
            UpdateState.ReadyToInstall(
                release = release,
                asset = asset,
                apkFile = apkFile,
                archiveVersionCode = verified.archiveVersionCode,
                verifiedByDigest = verified.verifiedByDigest,
            ),
        )
    }

    /** 先中断网络并取消 owner；退出后才删 .part、发布可下载状态及处理立即重试。 */
    fun cancelDownload() {
        synchronized(lock) {
            val operation = activeOperation
            if (operation?.asset != null) {
                operation.retryAfterDrain = null
                operation.handle.cancel()
                operation.job.cancel()
            }
            pendingPermissionInstall = null
            _dialogRequested.value = false
        }
    }

    /** 忽略当前提示的版本：后续静默检查不再弹出该版本，发布更新版本或手动检查仍正常提示。 */
    fun ignoreCurrentRelease() {
        synchronized(lock) {
            val tag =
                when (val s = _state.value) {
                    is UpdateState.Available -> s.release.tagName
                    is UpdateState.Failed -> s.release?.tagName
                    else -> return
                }
            if (!tag.isNullOrBlank()) preferences.ignoredUpdateTag(tag)
            pendingPermissionInstall = null
            _dialogRequested.value = false
            _state.value = UpdateState.Idle
        }
    }

    /** 用户明确点击授权后才记录一次续装意图；关闭弹窗或本次返回均会消费该意图。 */
    fun requestInstallPermission(): Boolean =
        synchronized(lock) {
            val current = _state.value as? UpdateState.NeedsInstallPermission ?: return false
            pendingPermissionInstall = null
            val opened = installer.openUnknownSourcesSettings()
            if (opened) {
                pendingPermissionInstall = current
            } else {
                _state.value =
                    UpdateState.Failed(
                        stage = UpdateFailureStage.INSTALL,
                        message = "无法打开系统授权页，请在系统「设置 → 安全与限制」中开启允许安装未知应用后重试",
                        retryable = true,
                        release = current.release,
                        asset = current.asset,
                    )
            }
            opened
        }

    /** 仅供明确的安装点击或此次授权返回调用，下载完成不得调用。 */
    fun installReadyApk() {
        synchronized(lock) {
            val ready =
                when (val current = _state.value) {
                    is UpdateState.ReadyToInstall -> current
                    is UpdateState.NeedsInstallPermission ->
                        UpdateState.ReadyToInstall(
                            current.release,
                            current.asset,
                            current.apkFile,
                            current.archiveVersionCode,
                            current.verifiedByDigest,
                        )
                    else -> return
                }
            pendingPermissionInstall = null
            if (!installer.canRequestPackageInstalls()) {
                _state.value =
                    UpdateState.NeedsInstallPermission(
                        ready.release,
                        ready.asset,
                        ready.apkFile,
                        ready.archiveVersionCode,
                        ready.verifiedByDigest,
                    )
                requestInstallPermission()
                return
            }
            _state.value = ready
            val err = installer.launchInstall(ready.apkFile)
            if (err != null) {
                _state.value =
                    UpdateState.Failed(
                        stage = UpdateFailureStage.INSTALL,
                        message = err,
                        retryable = true,
                        release = ready.release,
                        asset = ready.asset,
                    )
            }
        }
    }

    /** 普通回前台不会安装；仅本次明确打开的授权页返回可续装一次。 */
    fun onActivityResumed() {
        synchronized(lock) {
            val pending = pendingPermissionInstall ?: return
            pendingPermissionInstall = null
            if (_state.value === pending && installer.canRequestPackageInstalls()) {
                installReadyApk()
            }
        }
    }

    private fun updatesDir(): File = File(appContext.cacheDir, UPDATES_DIR_NAME)

    private fun sanitizeFileName(raw: String): String = raw.replace(Regex("""[^A-Za-z0-9._-]"""), "_")

    companion object {
        const val UPDATES_DIR_NAME = "updates"
        const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12h
        const val STALE_PART_TTL_MS = 72L * 60L * 60L * 1000L // 72h
        private const val PART_SUFFIX = ".part"
        private const val MAX_VERIFY_RETRY_SWITCHES = 2

        @Suppress("DEPRECATION")
        private fun readInstalledVersion(context: Context): Pair<String, Long> =
            runCatching {
                val info = context.packageManager.getPackageInfo(context.packageName, 0)
                val name = info.versionName?.takeIf { it.isNotBlank() } ?: "0.0.0"
                val code = PackageInfoCompat.getLongVersionCode(info)
                name to code
            }.getOrDefault("0.0.0" to 0L)
    }
}
