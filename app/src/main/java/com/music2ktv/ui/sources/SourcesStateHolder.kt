package com.music2ktv.ui.sources

import com.music2ktv.AppContainer
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.ui.SourceFormState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

internal sealed interface SourceSubmitOutcome {
    data class Added(
        val sourceId: Long,
    ) : SourceSubmitOutcome

    data class Edited(
        val identityChanged: Boolean,
        val scanStarted: Boolean,
        val maintenanceError: String?,
    ) : SourceSubmitOutcome
}

internal class SourcesStateHolder(
    private val app: AppContainer,
    private val scope: CoroutineScope,
    private val toast: (String) -> Unit,
    private val refreshCacheUsage: () -> Unit,
) {
    private val formState = MutableStateFlow<SourceFormState>(SourceFormState.Idle)
    private var editingId: Long? = null
    private var generation = 0
    private var submitJob: Job? = null
    val state =
        combine(app.sources.observe(), app.scans.states, formState, app.storage.volumes, ::SourcesUiState)
            .stateIn(scope, SharingStarted.WhileSubscribed(5_000), SourcesUiState())
    val actions =
        SourcesActions(
            onBeginAdd = { resetFormLocked(null) },
            onBeginEdit = { resetFormLocked(it.id) },
            onResetForm = { resetFormLocked(null) },
            onScan = ::scan,
            onDelete = ::delete,
            onRefreshStorage = app.storage::refresh,
            onSubmitNew = ::submitNew,
            onSubmitEdit = ::submitEdit,
        )

    private fun resetFormLocked(id: Long?) {
        generation++
        submitJob?.cancel()
        submitJob = null
        editingId = id
        formState.value = SourceFormState.Idle
    }

    private fun scan(id: Long) {
        if (!app.scans.scan(id)) toast("该数据源正在编辑或扫描中，请稍后再试")
    }

    private fun delete(source: SourceInfo) {
        scope.launch {
            try {
                val result = app.sourceEdits.applyDelete(source.id)
                toast(
                    buildString {
                        append("已删除数据源「${source.name}」及其 ${source.songCount} 首歌曲")
                        result.maintenanceError?.let { append("；旧缓存清理未完成：$it") }
                    },
                )
                refreshCacheUsage()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toast("删除数据源失败：${error.message ?: error.javaClass.simpleName}")
            }
        }
    }

    private fun submitNew(
        name: String,
        config: SourceConfig,
    ) = submit(name) { SourceSubmitOutcome.Added(app.sources.add(name, config)) }

    private fun submitEdit(
        name: String,
        config: SourceConfig,
        passwordChange: SourceRepository.PasswordChange,
    ) {
        val id = requireNotNull(editingId) { "没有正在编辑的数据源" }
        submit(name) {
            val result = app.sourceEdits.applyEdit(id, name, config, passwordChange)
            SourceSubmitOutcome.Edited(result.identityChanged, result.scanStarted, result.maintenanceError)
        }
    }

    private fun submit(
        name: String,
        action: suspend () -> SourceSubmitOutcome,
    ) {
        if (formState.value == SourceFormState.Testing) return
        val attempt = generation
        formState.value = SourceFormState.Testing
        submitJob?.cancel()
        submitJob =
            scope.launch {
                try {
                    when (val result = action()) {
                        is SourceSubmitOutcome.Added -> {
                            val started = app.scans.scan(result.sourceId)
                            toast("已添加「$name」" + if (started) "，正在扫描歌曲" else "，扫描尚未启动，请稍后重试")
                        }
                        is SourceSubmitOutcome.Edited ->
                            toast(
                                buildString {
                                    append("已保存「$name」")
                                    if (result.identityChanged) append(if (result.scanStarted) "，连接信息已变更，正在重新扫描" else "，连接信息已变更")
                                    result.maintenanceError?.let { append("；旧缓存清理未完成：$it") }
                                },
                            )
                    }
                    if (attempt == generation) formState.value = SourceFormState.Saved
                    refreshCacheUsage()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    val message = error.message ?: error.javaClass.simpleName
                    if (attempt == generation) formState.value = SourceFormState.Error(message) else toast("保存失败：$message")
                }
            }
    }
}
