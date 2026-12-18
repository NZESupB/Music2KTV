package com.music2ktv.data.library

import com.music2ktv.data.db.KnownSong
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceFs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

/** 扫描所属配置已经变化（编辑/删除/新一轮扫描），本次结果必须整体丢弃，不得写库。 */
internal class StaleScanException : IOException("扫描结果已过期")

/**
 * 在应用进程内执行扫描（用户通常在数据源页等待结果），同一数据源同时只跑一个扫描。
 * 结果与错误同时写回数据源记录，界面重进后仍可看到上次扫描状态。
 *
 * 并发约束（编辑/删除与扫描必须互斥）：
 * - 每个 sourceId 有一个 epoch；[withExclusiveSource] 期间 `editing=true` 并推进 epoch，
 *   因此编辑中 [scan] 直接拒绝启动，且在途扫描的 `apply`/`recordScan` 全部失效（[StaleScanException]），
 *   旧任务不可能把旧服务器歌曲写回新配置；
 * - 整个「停扫—网络验证—事务更新—启动新扫」都在同一把按源互斥锁内完成，手机网页（LAN）等
 *   其他入口也只能走这里，无法在编辑中途重新启动旧配置扫描。
 */
class ScanManager(
    private val scope: CoroutineScope,
    private val store: SongStore,
    private val loadConfig: suspend (Long) -> SourceConfig,
    private val openFs: (SourceConfig) -> SourceFs,
    private val recordScan: suspend (Long, String?) -> Unit,
) {
    private class Gate {
        val mutex = Mutex()
        var epoch = 0L
        var editing = false
        var job: Job? = null
    }

    private val gates = HashMap<Long, Gate>()
    private val _states = MutableStateFlow<Map<Long, ScanState>>(emptyMap())
    val states: StateFlow<Map<Long, ScanState>> = _states.asStateFlow()

    private fun gateFor(sourceId: Long): Gate = synchronized(gates) { gates.getOrPut(sourceId) { Gate() } }

    /**
     * 启动扫描；该数据源正在编辑或已有扫描在跑时返回 false（调用方据此提示“正在编辑/扫描中”）。
     */
    fun scan(sourceId: Long): Boolean {
        val gate = gateFor(sourceId)
        synchronized(gate) {
            if (gate.editing) return false
            if (gate.job?.isActive == true) return false
            gate.epoch += 1L
            val epoch = gate.epoch
            set(sourceId, ScanState.Running(null))
            gate.job = scope.launch(Dispatchers.IO) { runScan(sourceId, epoch) }
        }
        return true
    }

    /** 扫描主循环：成功写状态/记录；旧 epoch 或编辑中则整体丢弃（不写歌曲、不写扫描状态）。 */
    private suspend fun runScan(
        sourceId: Long,
        epoch: Long,
    ) {
        val state =
            try {
                openFs(loadConfig(sourceId)).use { fs ->
                    val result =
                        LibraryScanner(GuardedStore(sourceId, epoch))
                            .scan(sourceId, fs) { p -> set(sourceId, ScanState.Running(p)) }
                    ScanState.Done(result)
                }
            } catch (_: StaleScanException) {
                null
            } catch (e: IOException) {
                ScanState.Failed(e.message ?: "读取数据源失败")
            } catch (e: IllegalArgumentException) {
                ScanState.Failed(e.message ?: "数据源配置无效")
            }
        if (state == null) return
        if (!isCurrent(sourceId, epoch)) return
        recordScan(sourceId, (state as? ScanState.Failed)?.message)
        if (isCurrent(sourceId, epoch)) set(sourceId, state)
    }

    /**
     * 取得该数据源的独占权：期间禁止新扫描，并使在途扫描失效；结束后才允许新扫描。
     * 所有编辑/删除入口都必须经由这里包裹「停扫—验证—事务更新—启动新扫」。
     */
    suspend fun <T> withExclusiveSource(
        sourceId: Long,
        block: suspend () -> T,
    ): T {
        val gate = gateFor(sourceId)
        return gate.mutex.withLock {
            val running: Job?
            synchronized(gate) {
                gate.editing = true
                gate.epoch += 1L
                running = gate.job
            }
            try {
                // 取消旧扫描并等待退出也属于独占期：取消编辑时它会抛 CancellationException，
                // 必须由 finally 释放 editing，否则该源会被永久误判“正在编辑”。epoch 已推进，
                // 旧任务即使晚退也不可能再写库。
                running?.cancelAndJoin()
                block()
            } finally {
                synchronized(gate) {
                    gate.editing = false
                    gate.job = null
                }
                _states.update { it - sourceId }
            }
        }
    }

    /**
     * 独占源并在收尾时**原子**启动重扫：`block` 返回后仍在门禁锁内先释放 editing、再登记扫描，
     * 使同源下一次编辑/删除无法插到「提交+维护」与「重扫登记」之间（不会因 editing=true 被拒绝而伪报，
     * 也不会在已删除源上启动——调用方应在 block 内用 exists 结果计算 shouldScan）。
     * `block` 抛出（含取消）时不启动扫描，门禁照常释放。返回 (block 结果, 是否真的启动了扫描)。
     */
    suspend fun <T> withExclusiveSourceAndMaybeScan(
        sourceId: Long,
        shouldScan: (T) -> Boolean,
        block: suspend () -> T,
    ): Pair<T, Boolean> {
        val gate = gateFor(sourceId)
        return gate.mutex.withLock {
            val running: Job?
            synchronized(gate) {
                gate.editing = true
                gate.epoch += 1L
                running = gate.job
            }
            var started = false
            try {
                running?.cancelAndJoin()
                val result = block()
                if (shouldScan(result)) started = startScanLocked(gate, sourceId)
                result to started
            } finally {
                synchronized(gate) {
                    gate.editing = false
                    // 已启动新扫描时保留其 job；否则清空
                    if (!started) gate.job = null
                }
                if (!started) _states.update { it - sourceId }
            }
        }
    }

    /**
     * 在门禁锁持有期间原子启动扫描：先释放 editing 允许扫描，再登记 gate.job；解锁后后续编辑才会进入。
     * 返回是否真的启动（gate 已有在跑 job 则拒绝）。
     */
    private fun startScanLocked(
        gate: Gate,
        sourceId: Long,
    ): Boolean =
        synchronized(gate) {
            gate.editing = false
            if (gate.job?.isActive == true) {
                false
            } else {
                gate.epoch += 1L
                val epoch = gate.epoch
                set(sourceId, ScanState.Running(null))
                gate.job = scope.launch(Dispatchers.IO) { runScan(sourceId, epoch) }
                true
            }
        }

    /** 取消失败或不关心的扫描（不进入编辑语义时使用）。 */
    suspend fun cancelAndJoin(sourceId: Long) {
        val gate = gateFor(sourceId)
        val job = synchronized(gate) { gate.job }
        job?.cancelAndJoin()
        _states.update { it - sourceId }
    }

    fun cancel(sourceId: Long) {
        val gate = gateFor(sourceId)
        synchronized(gate) { gate.job }?.cancel()
        _states.update { it - sourceId }
    }

    private fun isCurrent(
        sourceId: Long,
        epoch: Long,
    ): Boolean {
        val gate = gateFor(sourceId)
        synchronized(gate) {
            return !gate.editing && gate.epoch == epoch
        }
    }

    private fun set(
        id: Long,
        state: ScanState,
    ) = _states.update { it + (id to state) }

    /** 包一层 epoch 校验：过期扫描的读写都直接失败，绝不落库。 */
    private inner class GuardedStore(
        private val sourceId: Long,
        private val epoch: Long,
    ) : SongStore {
        override suspend fun known(sourceId: Long): List<KnownSong> {
            if (!isCurrent(this.sourceId, epoch)) throw StaleScanException()
            return store.known(sourceId)
        }

        override suspend fun apply(
            upserts: List<SongEntity>,
            deletes: List<Long>,
        ) {
            if (!isCurrent(sourceId, epoch)) throw StaleScanException()
            store.apply(upserts, deletes)
        }
    }
}
