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
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.data.source.StorageVolumeInfo
import com.music2ktv.engine.template.KtvTemplate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ToastMessage(
    val id: Long,
    val text: String,
)

/** 添加数据源表单的提交状态。 */
sealed interface AddSourceState {
    data object Idle : AddSourceState

    data object Testing : AddSourceState

    data class Error(
        val message: String,
    ) : AddSourceState

    data object Added : AddSourceState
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
    val templateRepository = app.templates
    val templates = templateRepository.all
    val template = templateRepository.selected
    val artwork = app.artwork
    val lan = app.lan
    val microphone = app.microphone
    val storage = app.storage

    private val _toast = MutableStateFlow<ToastMessage?>(null)
    val toast: StateFlow<ToastMessage?> = _toast.asStateFlow()

    private val _addState = MutableStateFlow<AddSourceState>(AddSourceState.Idle)
    val addState: StateFlow<AddSourceState> = _addState.asStateFlow()

    private var handledLanErrorId = lan.state.value.errorId
    private var pendingAutoStartFeedback = false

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
    }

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

    fun cycleTemplate() {
        val all = templates.value
        val next = (all.indexOfFirst { it.id == template.value.id } + 1) % all.size
        preferences.selectTemplate(all[next].id)
    }

    fun saveTemplate(value: KtvTemplate) =
        viewModelScope.launch {
            try {
                templateRepository.save(value)
                toast("模板已保存")
            } catch (e: IllegalArgumentException) {
                toast(e.message ?: "模板无效")
            }
        }

    fun copyTemplate(value: KtvTemplate) =
        viewModelScope.launch {
            try {
                templateRepository.duplicate(value)
                toast("已创建模板副本")
            } catch (e: IllegalArgumentException) {
                toast(e.message ?: "模板无效")
            }
        }

    fun resetTemplate(id: String) =
        viewModelScope.launch {
            templateRepository.reset(id)
            toast("模板已重置")
        }

    private val _query = MutableStateFlow("")
    val query: StateFlow<String> = _query.asStateFlow()
    private val _browse = MutableStateFlow(BrowseSelection())
    val browse = _browse.asStateFlow()
    val artists = app.library.artists().stateIn(emptyList())
    val folders = app.library.folders().stateIn(emptyList())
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

    fun typeKey(key: Char) = setQuery(_query.value + key)

    fun deleteKey() {
        _browse.value = _browse.value.copy(page = 0)
        _query.value = _query.value.dropLast(1)
    }

    fun clearQuery() {
        _browse.value = _browse.value.copy(page = 0)
        _query.value = ""
    }

    fun enqueue(song: SongRow) =
        viewModelScope.launch {
            val position = app.library.enqueue(song.id)
            toast("已点「${song.title}」· 排在第 $position 位")
        }

    fun moveToTop(item: QueueRow) =
        viewModelScope.launch {
            app.library.moveToTop(item.queueId)
            toast("「${item.title}」已置顶")
        }

    fun removeFromQueue(item: QueueRow) =
        viewModelScope.launch {
            app.library.removeFromQueue(item.queueId)
            toast("已移除「${item.title}」")
        }

    fun scan(sourceId: Long) = app.scans.scan(sourceId)

    fun deleteSource(source: SourceInfo) =
        viewModelScope.launch {
            app.scans.cancel(source.id)
            app.sources.delete(source.id)
            toast("已删除数据源「${source.name}」及其 ${source.songCount} 首歌曲")
        }

    fun storageVolumes(): List<StorageVolumeInfo> = app.storageVolumes()

    /** 先试列根目录确认可访问，再保存并立即扫描；失败时不保存，错误原文展示在表单上。 */
    fun addSource(
        name: String,
        config: SourceConfig,
    ) {
        if (_addState.value == AddSourceState.Testing) return
        _addState.value = AddSourceState.Testing
        viewModelScope.launch {
            val error =
                withContext(Dispatchers.IO) {
                    runCatching { app.sources.openFs(config).use { it.list("") } }.exceptionOrNull()
                }
            if (error != null) {
                _addState.value = AddSourceState.Error(error.message ?: error.javaClass.simpleName)
                return@launch
            }
            val id = app.sources.add(name, config)
            app.scans.scan(id)
            _addState.value = AddSourceState.Added
            toast("已添加「$name」，正在扫描歌曲")
        }
    }

    fun resetAddState() {
        _addState.value = AddSourceState.Idle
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
