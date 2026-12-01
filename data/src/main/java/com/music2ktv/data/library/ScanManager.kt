package com.music2ktv.data.library

import com.music2ktv.data.source.SourceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.IOException

sealed interface ScanState {
    data class Running(
        val progress: ScanProgress?,
    ) : ScanState

    data class Done(
        val result: ScanResult,
    ) : ScanState

    data class Failed(
        val message: String,
    ) : ScanState
}

/**
 * 在应用进程内执行扫描（用户通常在数据源页等待结果），同一数据源同时只跑一个扫描。
 * 结果与错误同时写回数据源记录，界面重进后仍可看到上次扫描状态。
 */
class ScanManager(
    private val scope: CoroutineScope,
    private val sources: SourceRepository,
    private val scanner: LibraryScanner,
) {
    private val _states = MutableStateFlow<Map<Long, ScanState>>(emptyMap())
    val states: StateFlow<Map<Long, ScanState>> = _states.asStateFlow()
    private val jobs = HashMap<Long, Job>()

    @Synchronized
    fun scan(sourceId: Long) {
        if (jobs[sourceId]?.isActive == true) return
        set(sourceId, ScanState.Running(null))
        jobs[sourceId] =
            scope.launch(Dispatchers.IO) {
                val state =
                    try {
                        sources.openFs(sources.config(sourceId)).use { fs ->
                            val result = scanner.scan(sourceId, fs) { p -> set(sourceId, ScanState.Running(p)) }
                            ScanState.Done(result)
                        }
                    } catch (e: IOException) {
                        ScanState.Failed(e.message ?: "读取数据源失败")
                    } catch (e: IllegalArgumentException) {
                        ScanState.Failed(e.message ?: "数据源配置无效")
                    }
                sources.recordScan(sourceId, (state as? ScanState.Failed)?.message)
                set(sourceId, state)
            }
    }

    @Synchronized
    fun cancel(sourceId: Long) {
        jobs.remove(sourceId)?.cancel()
        _states.update { it - sourceId }
    }

    private fun set(
        id: Long,
        state: ScanState,
    ) = _states.update { it + (id to state) }
}
