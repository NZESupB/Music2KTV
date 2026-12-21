package com.music2ktv.data.update

import android.content.Context
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import com.music2ktv.data.core.HttpClients
import com.music2ktv.data.settings.SettingsStore
import com.music2ktv.engine.update.MirrorConfig
import com.music2ktv.engine.update.MirrorUrlRewriter
import com.music2ktv.engine.update.UpdateAsset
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
import java.io.IOException

/**
 * 应用内自动更新管理器：协调版本检测、12 小时静默节流、多镜像下载/校验、私有缓存清理与安装权限续装。
 *
 * 全部网络与文件校验在 [ioDispatcher] 执行；采用 single-flight 保证同时至多一个检查或下载任务运行。
 */
class UpdateManager internal constructor(
    private val context: Context,
    private val scope: CoroutineScope,
    private val preferences: SettingsStore,
    mirrorConfig: MirrorConfig = UpdateMirrorConfig.create(),
    private val client: UpdateDownloader = UpdateClient(mirrorConfig = mirrorConfig),
    verifier: ApkSignatureVerifier = ApkVerifier(context),
    private val installer: AppInstaller = ApkInstaller(context),
    private val clockMs: () -> Long = System::currentTimeMillis,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    installedVersionOverride: Pair<String, Long>? = null,
    supportedAbisOverride: List<String>? = null,
) {
    constructor(
        context: Context,
        scope: CoroutineScope,
        preferences: SettingsStore,
        sharedClient: OkHttpClient = HttpClients.shared(),
        mirrorConfig: MirrorConfig = UpdateMirrorConfig.create(),
    ) : this(
        context = context,
        scope = scope,
        preferences = preferences,
        mirrorConfig = mirrorConfig,
        client = UpdateClient(sharedClient, mirrorConfig),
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

    private val packages by lazy { UpdatePackageStore(appContext.cacheDir, verifier, currentVersionCode, clockMs) }
    private val downloads by lazy {
        UpdateDownloadCoordinator(client, verifier, preferences, packages, currentVersionName, currentVersionCode)
    }
    private val officialUrls = MirrorUrlRewriter(mirrorConfig)
    private val checks =
        UpdateCheckCoordinator(
            client,
            preferences,
            currentVersionName,
            currentVersionCode,
            supportedAbis,
            clockMs,
            isAllowedDownloadUrl = { officialUrls.isAllowedOfficialUrl(it) },
        )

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

    internal fun cleanupUpdatesDir() = packages.cleanup()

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
                    checks.check(manual, operation.handle) { state, requestDialog -> publish(operation, state, requestDialog) }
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
                    val part = packages.partFile(operation.asset)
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
                    downloads.downloadAndVerify(
                        release,
                        asset,
                        forceDirect,
                        operation.handle,
                        publish = { publish(operation, it) },
                        onMirrorSelected = { label ->
                            synchronized(lock) {
                                val current = _state.value
                                if (current is UpdateState.Downloading) {
                                    publish(operation, current.copy(activeMirrorLabel = label))
                                }
                            }
                        },
                    )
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

    companion object {
        const val UPDATES_DIR_NAME = "updates"
        const val AUTO_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12h
        const val STALE_PART_TTL_MS = 72L * 60L * 60L * 1000L // 72h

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
