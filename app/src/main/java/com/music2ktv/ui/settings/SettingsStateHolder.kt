package com.music2ktv.ui.settings

import com.music2ktv.AppContainer
import com.music2ktv.data.playback.CacheLimitOutcome
import com.music2ktv.engine.io.ByteFormat
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.update.MirrorUrlRewriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal class SettingsStateHolder(
    private val app: AppContainer,
    private val scope: CoroutineScope,
    private val toast: (String) -> Unit,
) {
    private val cacheUsage = MutableStateFlow(0L)
    private var handledLanErrorId = 0L
    private var pendingAutoStartFeedback = false
    private var lastManualUpToDateAt = 0L
    val state =
        combine(app.preferences.state, app.lan.state, cacheUsage, app.updates.state) { settings, lan, usage, update ->
            SettingsUiState(
                settings,
                lan,
                usage,
                update,
                app.updates.currentVersionName,
                app.updates.currentVersionCode,
                app.updates.supportedAbis,
            )
        }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), SettingsUiState(settings = app.preferences.state.value))
    val actions =
        SettingsActions(
            setAnimations = { savePreference { app.preferences.animations(it) } },
            setLightTheme = { savePreference { app.preferences.lightTheme(it) } },
            setLanAutoStart = ::setLanAutoStart,
            setLyricFontSize = { savePreference { app.preferences.lyricFontSize(it) } },
            setLyricFont = { savePreference { app.preferences.lyricFont(it) } },
            setShowTranslation = { savePreference { app.preferences.showTranslation(it) } },
            clearPlaybackCache = ::clearPlaybackCache,
            setCacheMaxBytes = ::setCacheMaxBytes,
            setProviderEnabled = { id, enabled -> savePreference { app.preferences.providerEnabled(id, enabled) } },
            setProviderFirst = { if (app.preferences.providerFirst(it)) toast("已自动保存") },
            openUpdateDialog = app.updates::openDialog,
            installReadyApk = { app.updates.installReadyApk() },
            checkForUpdates = app.updates::checkForUpdates,
            setAutoCheckUpdate = { savePreference { app.preferences.autoCheckUpdate(it) } },
            setUpdateMirrorMode = { savePreference { app.preferences.updateMirrorMode(it) } },
            saveCustomUpdateMirror = ::saveCustomMirror,
            refreshCacheUsage = ::refreshCacheUsage,
        )

    init {
        scope.launch {
            app.lan.state.collect { state ->
                if (state.error != null && state.errorId != 0L && state.errorId != handledLanErrorId) {
                    handledLanErrorId = state.errorId
                    val prefix =
                        when {
                            pendingAutoStartFeedback -> "偏好已保存，但手机点歌启动失败"
                            app.preferences.state.value.lanAutoStart -> "手机点歌自动启动失败"
                            else -> "手机点歌启动失败"
                        }
                    pendingAutoStartFeedback = false
                    toast("$prefix：${state.error}")
                } else if (state.running) {
                    pendingAutoStartFeedback = false
                }
            }
        }
        scope.launch {
            app.updates.state.collect { state ->
                if (state is com.music2ktv.data.update.UpdateState.UpToDate && state.manual && state.checkedAtMs != lastManualUpToDateAt) {
                    lastManualUpToDateAt = state.checkedAtMs
                    toast("当前已是最新版本 v${app.updates.currentVersionName}")
                }
            }
        }
    }

    private fun savePreference(action: () -> Unit) {
        action()
        toast("已自动保存")
    }

    fun setLanAutoStart(enabled: Boolean) {
        app.preferences.lanAutoStart(enabled)
        if (enabled && !app.lan.state.value.running && !app.lan.state.value.starting) {
            pendingAutoStartFeedback = true
            app.lan.start()
            val current = app.lan.state.value
            when {
                current.error != null && current.errorId != 0L -> {
                    handledLanErrorId = current.errorId
                    pendingAutoStartFeedback = false
                    toast("偏好已保存，但手机点歌启动失败：${current.error}")
                }
                current.running -> {
                    pendingAutoStartFeedback = false
                    toast("已自动保存")
                }
                else -> toast("偏好已自动保存，正在启动手机点歌…")
            }
            return
        }
        pendingAutoStartFeedback = false
        toast("已自动保存")
    }

    private fun saveCustomMirror(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            app.preferences.updateCustomMirror("")
            toast("已清除自定义镜像")
            return null
        }
        val normalized =
            MirrorUrlRewriter.normalizeCustomMirrorPrefix(trimmed)
                ?: return "请输入合法的 https:// 镜像前缀（不含查询参数或账号密码）"
        app.preferences.updateCustomMirror(normalized)
        toast("自定义镜像已保存")
        return null
    }

    private fun setCacheMaxBytes(bytes: Long) {
        val normalized = DiskCachePolicy.normalizeMaxBytes(bytes)
        scope.launch {
            when (val outcome = app.playback.setCacheMaxBytes(normalized)) {
                is CacheLimitOutcome.Rejected -> toast(outcome.reason)
                is CacheLimitOutcome.Applied -> {
                    refreshCacheUsage()
                    toast(
                        if (outcome.droppedActive) {
                            "上限已改为 ${ByteFormat.formatBytes(normalized)}；当前播放曲目超过新上限，已停止缓存并改为直读"
                        } else {
                            "已自动保存，磁盘缓存上限 ${ByteFormat.formatBytes(normalized)}"
                        },
                    )
                }
            }
        }
    }

    private fun clearPlaybackCache() {
        scope.launch {
            try {
                val freed = app.playback.clearCache()
                refreshCacheUsage()
                toast("已清理磁盘缓存 ${ByteFormat.formatBytes(freed)}（当前播放曲目保留）")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast("清理缓存失败：${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    fun refreshCacheUsage() {
        cacheUsage.value = app.playback.cacheUsageBytes()
    }
}
