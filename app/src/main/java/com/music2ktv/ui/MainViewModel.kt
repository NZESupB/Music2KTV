package com.music2ktv.ui

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.music2ktv.AppContainer
import com.music2ktv.Music2KtvApp
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongRow
import com.music2ktv.data.library.FolderRow
import com.music2ktv.data.library.ScanState
import com.music2ktv.data.playback.CacheLimitOutcome
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.data.update.UpdateState
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.MirrorUrlRewriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class ToastMessage(
    val id: Long,
    val text: String,
)

/** 数据源表单的提交状态（新增与编辑共用）。 */
sealed interface SourceFormState {
    data object Idle : SourceFormState

    data object Testing : SourceFormState

    data class Error(
        val message: String,
    ) : SourceFormState

    data object Saved : SourceFormState
}

enum class BrowseMode(
    val label: String,
) {
    SEARCH("首字母"),
    ARTIST("歌手"),
    FOLDER("文件夹"),
}

data class BrowseSelection(
    val mode: BrowseMode = BrowseMode.SEARCH,
    val artist: String? = null,
    val folder: FolderRow? = null,
    val page: Int = 0,
)

/** 主界面共享状态：曲库、队列、数据源、扫描与提示。各页面只读取自己需要的部分。 */
@OptIn(ExperimentalCoroutinesApi::class)
class MainViewModel(
    private val app: AppContainer,
) : ViewModel() {
    val queue: StateFlow<List<QueueRow>> = app.library.queue().stateIn(emptyList())
    private val _addingSongs = MutableStateFlow<Set<Long>>(emptySet())
    val addingSongs = _addingSongs.asStateFlow()
    val songCount: StateFlow<Int> = app.library.songCount().stateIn(0)
    val sources: StateFlow<List<SourceInfo>> = app.sources.observe().stateIn(emptyList())
    val scans: StateFlow<Map<Long, ScanState>> = app.scans.states
    val player = app.playback
    val playback = player.state
    val levels = player.levels
    val lyricRepository = app.lyrics
    val lyrics = lyricRepository.state
    val preferences = app.preferences
    val settings = preferences.state
    val artwork = app.artwork
    val updates = app.updates
    val updateState: StateFlow<UpdateState> = updates.state
    val updateDialogRequested: StateFlow<Boolean> = updates.dialogRequested
    val lan = app.lan
    val microphone = app.microphone
    val storage = app.storage

    private val _toast = MutableStateFlow<ToastMessage?>(null)
    val toast: StateFlow<ToastMessage?> = _toast.asStateFlow()

    private val _formState = MutableStateFlow<SourceFormState>(SourceFormState.Idle)
    val formState: StateFlow<SourceFormState> = _formState.asStateFlow()

    /** 正在编辑的数据源 id；null 表示新增。 */
    private val _editingId = MutableStateFlow<Long?>(null)
    val editingId: StateFlow<Long?> = _editingId.asStateFlow()

    /** 表单代次：关闭/重开表单后，旧的提交不得回写状态（避免污染下一份表单）。 */
    private var formGeneration = 0
    private var submitJob: Job? = null

    private val _cacheUsage = MutableStateFlow(0L)
    val cacheUsage: StateFlow<Long> = _cacheUsage.asStateFlow()

    private var handledLanErrorId = lan.state.value.errorId
    private var pendingAutoStartFeedback = false
    private var lastManualUpToDateAt = 0L

    init {
        val initialLan = lan.state.value
        if (initialLan.error != null && initialLan.errorId != 0L) {
            handledLanErrorId = initialLan.errorId
            val prefix = if (preferences.state.value.lanAutoStart) "手机点歌自动启动失败" else "手机点歌启动失败"
            toast("$prefix：${initialLan.error}")
        }
        viewModelScope.launch {
            lan.state.collect { state ->
                if (state.error != null && state.errorId != 0L && state.errorId != handledLanErrorId) {
                    handledLanErrorId = state.errorId
                    val prefix =
                        when {
                            pendingAutoStartFeedback -> {
                                pendingAutoStartFeedback = false
                                "偏好已保存，但手机点歌启动失败"
                            }
                            preferences.state.value.lanAutoStart -> "手机点歌自动启动失败"
                            else -> "手机点歌启动失败"
                        }
                    toast("$prefix：${state.error}")
                } else if (state.running) {
                    pendingAutoStartFeedback = false
                }
            }
        }
        viewModelScope.launch {
            updateState.collect { state ->
                if (state is UpdateState.UpToDate && state.manual && state.checkedAtMs != lastManualUpToDateAt) {
                    lastManualUpToDateAt = state.checkedAtMs
                    toast("当前已是最新版本 v${updates.currentVersionName}")
                }
            }
        }
    }

    fun setAutoCheckUpdate(enabled: Boolean) {
        preferences.autoCheckUpdate(enabled)
        toast("已自动保存")
    }

    fun setUpdateMirrorMode(mode: MirrorMode) {
        preferences.updateMirrorMode(mode)
        toast("已自动保存")
    }

    /** 校验并保存自定义 HTTPS 镜像前缀；返回 null 表示保存成功，非空为校验错误提示。 */
    fun saveCustomUpdateMirror(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) {
            preferences.updateCustomMirror("")
            toast("已清除自定义镜像")
            return null
        }
        val normalized =
            MirrorUrlRewriter.normalizeCustomMirrorPrefix(trimmed)
                ?: return "请输入合法的 https:// 镜像前缀（不含查询参数或账号密码）"
        preferences.updateCustomMirror(normalized)
        toast("自定义镜像已保存")
        return null
    }

    fun checkForUpdates(manual: Boolean) = updates.checkForUpdates(manual)

    fun startUpdateDownload(forceDirect: Boolean = false) = updates.startDownload(forceDirect)

    fun cancelUpdateDownload() = updates.cancelDownload()

    fun ignoreUpdateRelease() = updates.ignoreCurrentRelease()

    fun openUpdateDialog() = updates.openDialog()

    fun dismissUpdateDialog() = updates.dismissDialog()

    fun requestInstallPermission() = updates.requestInstallPermission()

    fun installReadyApk() = updates.installReadyApk()

    fun onUpdateResume() = updates.onActivityResumed()

    fun startPlayback() = player.start()

    fun setAnimations(enabled: Boolean) {
        preferences.animations(enabled)
        toast("已自动保存")
    }

    fun setLanAutoStart(enabled: Boolean) {
        preferences.lanAutoStart(enabled)
        if (enabled && !lan.state.value.running && !lan.state.value.starting) {
            pendingAutoStartFeedback = true
            lan.start()
            val current = lan.state.value
            if (current.error != null && current.errorId != 0L) {
                handledLanErrorId = current.errorId
                pendingAutoStartFeedback = false
                toast("偏好已保存，但手机点歌启动失败：${current.error}")
            } else if (current.running) {
                pendingAutoStartFeedback = false
                toast("已自动保存")
            } else {
                toast("偏好已自动保存，正在启动手机点歌…")
            }
            return
        }
        pendingAutoStartFeedback = false
        toast("已自动保存")
    }

    fun setProviderEnabled(
        id: String,
        enabled: Boolean,
    ) {
        preferences.providerEnabled(id, enabled)
        toast("已自动保存")
    }

    fun setProviderFirst(id: String) {
        if (preferences.providerFirst(id)) {
            toast("已自动保存")
        }
    }

    fun setLyricFontSize(sizeSp: Int) {
        preferences.lyricFontSize(sizeSp)
        toast("已自动保存")
    }

    fun setLyricFont(font: LyricFont) {
        preferences.lyricFont(font)
        toast("已自动保存")
    }

    fun cycleLyricFont() {
        val entries = LyricFont.entries
        val next = entries[(entries.indexOf(settings.value.lyricFont) + 1) % entries.size]
        setLyricFont(next)
    }

    fun setShowTranslation(enabled: Boolean) {
        preferences.showTranslation(enabled)
        toast("已自动保存")
    }

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()
    private val _browse = MutableStateFlow(BrowseSelection())
    val browse = _browse.asStateFlow()

    // 分类页离开就停掉全库查询，避免扫描批次触发无用的路径分组和排序。保留最后的结果供返回时显示。
    val artists = app.library.artists().stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())
    val folders = app.library.folders().stateIn(viewModelScope, SharingStarted.WhileSubscribed(), emptyList())
    val results: StateFlow<List<SongRow>> =
        combine(_query, _browse) { query, selection -> query to selection }
            .flatMapLatest { (query, selection) ->
                app.library.search(
                    query,
                    PAGE_SIZE,
                    selection.page * PAGE_SIZE,
                    selection.artist,
                    selection.folder?.sourceId,
                    selection.folder?.let { if (it.path.isEmpty()) "" else "${it.path}/" },
                )
            }.stateIn(emptyList())

    fun browseMode(mode: BrowseMode) {
        _query.value = ""
        _browse.value = BrowseSelection(mode)
    }

    fun browseArtist(name: String) {
        _browse.value = BrowseSelection(BrowseMode.ARTIST, artist = name)
    }

    fun browseFolder(folder: FolderRow) {
        _browse.value = BrowseSelection(BrowseMode.FOLDER, folder = folder)
    }

    fun browsePage(delta: Int) {
        val current = _browse.value
        _browse.value = current.copy(page = (current.page + delta).coerceAtLeast(0))
    }

    fun setQuery(text: String) {
        _browse.value = _browse.value.copy(page = 0)
        _query.value = normalizeQuery(text)
    }

    fun tvSongs(
        query: String,
        batch: BrowseSelection,
    ): Flow<List<SongRow>> =
        app.library.search(
            query,
            PAGE_SIZE + 1,
            batch.page * PAGE_SIZE,
            batch.artist,
            batch.folder?.sourceId,
            batch.folder?.let { if (it.path.isEmpty()) "" else "${it.path}/" },
        )

    fun clearQuery() {
        _browse.value = _browse.value.copy(page = 0)
        _query.value = ""
    }

    fun enqueue(
        song: SongRow,
        onDuplicate: (() -> Unit)? = null,
    ) = viewModelScope.launch {
        if (song.id in _addingSongs.value) {
            toast("「${song.title}」正在点歌，请稍候")
            return@launch
        }
        _addingSongs.value += song.id
        try {
            val position =
                if (onDuplicate == null) {
                    app.library.enqueue(song.id)
                } else {
                    app.library.enqueueIfAbsent(song.id) ?: return@launch onDuplicate()
                }
            toast("已点「${song.title}」· 排在第 $position 位")
        } catch (error: android.database.sqlite.SQLiteException) {
            toast("点歌失败，请检查曲库 · ${error.javaClass.simpleName}")
        } finally {
            _addingSongs.value -= song.id
        }
    }

    fun moveToTop(item: QueueRow) =
        viewModelScope.launch {
            app.library.moveToTop(item.queueId)
            toast("「${item.title}」已排到下一首")
        }

    fun removeFromQueue(item: QueueRow) =
        viewModelScope.launch {
            app.library.removeFromQueue(item.queueId)
            toast("已移除「${item.title}」")
        }

    fun scan(sourceId: Long) {
        if (!app.scans.scan(sourceId)) {
            toast("该数据源正在编辑或扫描中，请稍后再试")
        }
    }

    fun deleteSource(source: SourceInfo) =
        viewModelScope.launch {
            try {
                // 删除的停旧播放/旧 key 失效/删库由协调器在按源门禁内以 NonCancellable 完成（G6）。
                val result = app.sourceEdits.applyDelete(source.id)
                toast(
                    buildString {
                        append("已删除数据源「${source.name}」及其 ${source.songCount} 首歌曲")
                        result.maintenanceError?.let { append("；旧缓存清理未完成：$it") }
                    },
                )
                refreshCacheUsage()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("删除数据源失败：${e.message ?: e.javaClass.simpleName}")
            }
        }

    fun storageVolumes(): List<StorageVolumeInfo> = app.storageVolumes()

    /** 新增：先验证可访问再保存并扫描；失败时不保存，错误原文展示在表单上。 */
    fun submitNewSource(
        name: String,
        config: SourceConfig,
    ) {
        submit(name) { app.sources.add(name, config) }
    }

    /**
     * 编辑：保留数据源 id 与队列关联。
     * 先停止旧扫描与旧播放，再写入新配置；只有连接信息变化时才清库重扫，改名称/凭据保留曲库。
     * 提交前验证可取消；提交已生效后，必要维护与重扫登记由受控收尾完成（G6，见 SourceEditCoordinator）。
     */
    fun submitEditedSource(
        name: String,
        config: SourceConfig,
        passwordChange: SourceRepository.PasswordChange,
    ) {
        submit(name) {
            val id = requireNotNull(_editingId.value) { "没有正在编辑的数据源" }
            val result = app.sourceEdits.applyEdit(id, name, config, passwordChange)
            EditOutcome(result.identityChanged, result.scanStarted, result.maintenanceError)
        }
    }

    /** 编辑提交结果：是否改变连接身份、重扫是否真的启动、提交后维护失败根因（三者分开反馈）。 */
    private data class EditOutcome(
        val identityChanged: Boolean,
        val scanStarted: Boolean,
        val maintenanceError: String?,
    )

    private fun submit(
        name: String,
        action: suspend () -> Any,
    ) {
        if (_formState.value == SourceFormState.Testing) return
        val generation = formGeneration
        _formState.value = SourceFormState.Testing
        submitJob?.cancel()
        submitJob =
            viewModelScope.launch {
                try {
                    when (val result = action()) {
                        is Long -> {
                            app.scans.scan(result)
                            toast("已添加「$name」，正在扫描歌曲")
                        }
                        is EditOutcome ->
                            toast(
                                buildString {
                                    append("已保存「$name」")
                                    if (result.identityChanged) {
                                        append(if (result.scanStarted) "，连接信息已变更，正在重新扫描" else "，连接信息已变更")
                                    }
                                    result.maintenanceError?.let { append("；旧缓存清理未完成：$it") }
                                },
                            )
                        is Boolean -> toast(if (result) "已保存「$name」，连接信息已变更" else "已保存「$name」")
                    }
                    // 表单已被关闭/被新表单取代时不再回写状态，避免污染下一份表单
                    if (generation == formGeneration) _formState.value = SourceFormState.Saved
                    refreshCacheUsage()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (generation == formGeneration) {
                        _formState.value = SourceFormState.Error(e.message ?: e.javaClass.simpleName)
                    } else {
                        toast("保存失败：${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }
    }

    fun beginAddSource() {
        formGeneration++
        submitJob?.cancel()
        submitJob = null
        _editingId.value = null
        _formState.value = SourceFormState.Idle
    }

    fun beginEditSource(source: SourceInfo) {
        formGeneration++
        submitJob?.cancel()
        submitJob = null
        _editingId.value = source.id
        _formState.value = SourceFormState.Idle
    }

    /** 关闭表单：作废提交前验证与 UI。
     * 已提交的本地事务不会回滚；其必要维护已由受控流程完成，不随表单取消（G6）。
     */
    fun resetFormState() {
        formGeneration++
        submitJob?.cancel()
        submitJob = null
        _formState.value = SourceFormState.Idle
    }

    fun setCacheMaxBytes(bytes: Long) {
        val normalized = DiskCachePolicy.normalizeMaxBytes(bytes)
        viewModelScope.launch {
            when (val outcome = player.setCacheMaxBytes(normalized)) {
                is CacheLimitOutcome.Rejected -> toast(outcome.reason)
                is CacheLimitOutcome.Applied -> {
                    refreshCacheUsage()
                    toast(
                        if (outcome.droppedActive) {
                            "上限已改为 ${DiskCachePolicy.formatBytes(normalized)}；当前播放曲目超过新上限，已停止缓存并改为直读"
                        } else {
                            "已自动保存，磁盘缓存上限 ${DiskCachePolicy.formatBytes(normalized)}"
                        },
                    )
                }
            }
        }
    }

    fun clearPlaybackCache() {
        viewModelScope.launch {
            try {
                val freed = player.clearCache()
                refreshCacheUsage()
                toast("已清理磁盘缓存 ${DiskCachePolicy.formatBytes(freed)}（当前播放曲目保留）")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("清理缓存失败：${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    fun refreshCacheUsage() {
        _cacheUsage.value = player.cacheUsageBytes()
    }

    private fun toast(text: String) {
        _toast.value = ToastMessage(System.nanoTime(), text)
    }

    private fun <T> Flow<T>.stateIn(initial: T): StateFlow<T> = stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initial)

    companion object {
        const val PAGE_SIZE = 100
        const val MAX_QUERY = 8

        internal data class NormalizedQueryState(
            val text: String,
            val selectionStart: Int,
            val selectionEnd: Int,
        )

        internal fun normalizeQuery(raw: String): String =
            raw
                .uppercase()
                .filter { it in 'A'..'Z' || it in '0'..'9' || it == ' ' }
                .take(MAX_QUERY)

        /** 规范化输入文本并把原始光标选区（锚点/焦点）映射到新文本偏移，共用同一过滤规则。 */
        internal fun normalizeQueryWithSelection(
            raw: String,
            selectionStart: Int,
            selectionEnd: Int,
        ): NormalizedQueryState {
            val normalized = normalizeQuery(raw)
            val mapOffset: (Int) -> Int = { offset ->
                normalizeQuery(raw.take(offset.coerceIn(0, raw.length))).length.coerceAtMost(normalized.length)
            }
            return NormalizedQueryState(
                text = normalized,
                selectionStart = mapOffset(selectionStart),
                selectionEnd = mapOffset(selectionEnd),
            )
        }

        val Factory =
            viewModelFactory {
                initializer { MainViewModel((this[APPLICATION_KEY] as Application as Music2KtvApp).container) }
            }
    }
}
