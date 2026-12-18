package com.music2ktv.data.coordinator

import com.music2ktv.data.library.ScanManager
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * 提交后维护（停旧播放 / 失效旧缓存 / 删源），由播放层实现。
 * 测试可注入可控栅栏，在「提交已落盘但维护尚未完成」处暂停以验证取消边界。
 */
interface SourceMaintenance {
    /**
     * 编辑提交（已生效）后执行：停旧播放并失效该源旧缓存。
     * [staleCacheKeys] 是**被替换版本**的旧 key 快照，由提交事务在删除旧行之前取得；实现方不得
     * 在此时重新查询歌曲表（行已被删除，只会得到空列表）。
     */
    suspend fun afterEdit(
        sourceId: Long,
        identityChanged: Boolean,
        staleCacheKeys: List<String>,
    )

    /** 删除前执行：停旧播放并失效该源旧缓存（随后才删库）。[staleCacheKeys] 同样为删除前的旧 key 快照。 */
    suspend fun afterDelete(
        sourceId: Long,
        staleCacheKeys: List<String>,
    )
}

/** 编辑结果：是否改变连接身份、重扫是否真的启动、提交后维护失败的可读根因（null 表示成功）。 */
data class EditResult(
    val identityChanged: Boolean,
    val scanStarted: Boolean,
    val maintenanceError: String?,
)

/** 删除结果：提交后维护失败的可读根因（null 表示成功；即便失败也已删库）。 */
data class DeleteResult(
    val maintenanceError: String?,
)

/**
 * 源编辑/删除的提交后编排（G6）。
 *
 * 关键约束：
 * - 网络验证在可取消区：取消发生在提交前则完全不写库；
 * - 一旦本地事务提交生效，维护与重扫登记由门禁内的受控收尾完成——表单 submitJob 被取消只撤销
 *   「尚未提交部分」与 UI 回写，不能把已有提交的维护/重扫一起丢掉（cancel-during-commit 边界）；
 * - DB 事务不含长网络/缓存等待；维护在提交后的 NonCancellable 内，且不越过同源后续编辑/删除；
 * - 重扫登记与门禁释放原子完成（[ScanManager.withExclusiveSourceAndMaybeScan]），不会被 editing=true
 *   拒绝后伪报；exists 在 NonCancellable 内确认，取消不会让结果完全不可见；
 * - 维护失败保留实际异常根因，不静默转 Boolean，不在根 scope 抛未捕获异常。
 */
class SourceEditCoordinator(
    private val repository: SourceRepository,
    private val scans: ScanManager,
    private val maintenance: SourceMaintenance,
) {
    /**
     * 编辑数据源并（连接身份变化时）重扫。
     * 验证阶段取消 → 不写库；提交后取消 → 维护与重扫仍完成一次。
     */
    suspend fun applyEdit(
        id: Long,
        name: String,
        config: SourceConfig,
        passwordChange: SourceRepository.PasswordChange,
    ): EditResult {
        val (commit, scanStarted) =
            scans.withExclusiveSourceAndMaybeScan(
                sourceId = id,
                shouldScan = { it.scanWanted },
                block = { commitAndMaintain(id, name, config, passwordChange) },
            )
        return EditResult(commit.identityChanged, scanStarted, commit.maintenanceError)
    }

    /**
     * 门禁内提交：验证可取消 → 事务提交(NonCancellable) → 维护 + 存在性确认(NonCancellable)。
     * 返回是否改变连接身份、是否需要重扫（源仍存在）、维护失败根因。
     */
    private suspend fun commitAndMaintain(
        id: Long,
        name: String,
        config: SourceConfig,
        passwordChange: SourceRepository.PasswordChange,
    ): CommitOutcome {
        // 验证在可取消区；取消发生在提交前则不写库（update 内部 ensureActive + 事务 NonCancellable）。
        // update 返回的 staleCacheKeys 来自事务内、删除旧行之前的快照——这是旧缓存能被清理的唯一来源。
        val commit = repository.update(id, name, config, passwordChange)
        // 提交已生效：此后即使 submitJob 被取消，也必须完成维护与存在性确认，供门禁原子启动重扫。
        return withContext(NonCancellable) {
            var error: String? = null
            try {
                maintenance.afterEdit(id, commit.identityChanged, commit.staleCacheKeys)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 只把可恢复异常当作缓存清理失败；保留真实根因（含类型），不静默转布尔
                error = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
            }
            val exists = repository.exists(id)
            CommitOutcome(commit.identityChanged, scanWanted = commit.identityChanged && exists, maintenanceError = error)
        }
    }

    /**
     * 删除数据源：停旧播放 / 失效旧缓存后再删库；维护失败保留根因但仍删库（用户意图是删除），
     * 且不在已删源上启动扫描。
     */
    suspend fun applyDelete(id: Long): DeleteResult {
        var error: String? = null
        scans.withExclusiveSource(id) {
            withContext(NonCancellable) {
                // 归档 key 必须在删库前取：删掉行之后就再也查不到这批旧缓存了
                val staleKeys = repository.staleCacheKeys(id)
                try {
                    maintenance.afterDelete(id, staleKeys)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                }
                repository.delete(id)
            }
        }
        return DeleteResult(error)
    }

    private data class CommitOutcome(
        val identityChanged: Boolean,
        val scanWanted: Boolean,
        val maintenanceError: String?,
    )
}
