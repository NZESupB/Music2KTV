@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.music2ktv.data.core.HttpClients
import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.library.Library
import com.music2ktv.data.ports.PlaybackTrackSource
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.data.vocal.VocalSeparationWorker
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.io.SongCacheKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/** 等播放 reader 在其 IO 线程真正 close 的上限；超时必须显式拒绝缩限，不能假装回收成功。 */
private const val READER_CLOSE_TIMEOUT_MS = 5_000L

/** 缩限过程中媒体连续切换时的重试上限；用尽则显式拒绝，不保存未落实的上限。 */
private const val MAX_MAINTENANCE_ATTEMPTS = 4

/**
 * [downloadBytesPerSec] 为当前歌曲的真实网络载荷速率：播放中与暂停回填期间都会更新，
 * 0 表示有下载会话但此刻无传输，null 表示没有会话（本地曲目、尚未打开、播放器已关闭数据源）。
 * [cachedBytes] 为当前歌曲已落盘的缓存字节；[downloadError] 只在回填真实失败时给出可读原因，
 * 与 [error]（播放失败）分开，避免把“缓存没下完”当成播不了。
 */
data class PlaybackState(
    val queueId: Long? = null,
    val song: SongEntity? = null,
    val singer: String? = null,
    val playing: Boolean = false,
    val buffering: Boolean = false,
    val downloadBytesPerSec: Long? = null,
    val cachedBytes: Long = 0L,
    val downloadError: String? = null,
    val positionMs: Long = 0,
    val durationMs: Long = 0,
    val sampledAtNs: Long = System.nanoTime(),
    val vocalCut: Boolean = false,
    val vocalStatus: String = "原唱",
    val vocalStrength: Float = 1f,
    val error: String? = null,
)

/** [setCacheMaxBytes] 的结果：应用成功或显式拒绝（不修改偏好）。 */
sealed interface CacheLimitOutcome {
    data class Applied(
        val droppedActive: Boolean,
    ) : CacheLimitOutcome

    data class Rejected(
        val reason: String,
    ) : CacheLimitOutcome
}

/**
 * 数据源模式切换的结果：三种情形必须区分，调用方行为完全不同。
 * - [Switched]：旧 reader 已确认退出、已用同一媒体快照重建缓存只读数据源（代次已推进）；
 * - [MediaChanged]：等待期间媒体换了一代，调用方必须按新能源曲重新决策；
 * - [Failed]：真实的失败（例如旧 reader 未在时限内退出），已恢复该媒体原本可读状态，需如实上报原因。
 *
 * 不能用单一 Boolean：那会把“换媒体”与“关闭超时” 当成同一个“超时”，调用方就无法区分
 * “该用新媒体重做”和“该报失败”。
 */
private sealed interface ModeSwitchOutcome {
    data object Switched : ModeSwitchOutcome

    data object MediaChanged : ModeSwitchOutcome

    data class Failed(
        val reason: String,
    ) : ModeSwitchOutcome
}

/** 所有播放器操作均在主线程；Room 队列是电视、手机和媒体键的唯一排队来源。 */
class PlaybackEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val library: Library,
    private val sources: SourceRepository,
    private val cache: PlaybackCache,
    private val preferences: Preferences,
    sharedClient: okhttp3.OkHttpClient = HttpClients.shared(),
    /** 等播放 reader 真正 close 的上限；生产用默认值，测试可注入更短上限以确定性覆盖超时分支。 */
    private val readerCloseTimeoutMs: Long = READER_CLOSE_TIMEOUT_MS,
) : PlaybackTrackSource {
    private val processor = KaraokeAudioProcessor()
    private val separation = VocalSeparationWorker(context, scope, sharedClient)
    private var separationSession: PlaybackSession? = null
    private var separationEpoch = -1L
    private var separationSuspended = false
    private val bufferingMonitor = PlaybackBufferingMonitor()
    val levels = processor.levels
    private val _state = MutableStateFlow(PlaybackState())
    val state = _state.asStateFlow()
    override val tracks: Flow<SongEntity?> = state.map { it.song }.distinctUntilChanged()

    override fun currentTrack(): SongEntity? = state.value.song

    val queue = library.queue().stateIn(scope, SharingStarted.Eagerly, emptyList())
    private var instance: ExoPlayer? = null
    private var started = false
    private var inEngineSeek = false
    private var loading: Job? = null
    private var startRequest: Job? = null
    private var positionPollingJob: Job? = null

    @Volatile
    private var currentUri: String? = null

    @Volatile
    private var currentCacheKey: String? = null

    @Volatile
    private var currentCacheBytes = 0L

    /** 当前媒体项：活动曲超限后按原位置/播放状态重建直读使用。 */
    private var currentMediaItem: MediaItem? = null

    /**
     * 当前媒体的字节需求协调器：播放只读数据源登记需求，[prefetcher] 是唯一网络 owner。
     * 换曲/删源/释放时关闭它，让所有等待者立即结束。
     */
    @Volatile
    private var currentDemand: PlaybackDemand? = null

    /**
     * 当前媒体会话：登记本次媒体打开的全部播放数据源及其真实 close。换歌/删源/队列移除/释放立即
     * invalidate（非阻塞），缩限删除活动缓存前 await 其 reader 真正关闭。
     */
    @Volatile
    private var currentSession: PlaybackSession? = null

    /**
     * 允许回填：当前歌曲已加载且可缓存时为 true；release/换歌/换源/错误期间为 false。
     * 回填在**正常播放与暂停期间都运行**（用户要求“暂停也可以缓冲”），播放器只读并阻塞等待其 hole。
     */
    private var prefetchAllowed = false

    /** 绑定到当前播放器实例：Service 销毁后重建播放器时必须复位（否则回填永久失效）。 */
    private var playerReleased = false

    /**
     * 媒体代次：每次绑定/作废当前媒体会话（load/next/stopForSource/release/超限重建）都在主线程推进。
     * 额度维护的每个挂起点返回后都必须重验代次，否则等待期间的切歌会被旧快照覆盖（A2/A3）。
     */
    @Volatile
    private var mediaEpoch = 0L

    /** 额度维护（缩限/清理）串行执行：两次维护不得交叉取消对方 writer 或互相覆盖偏好。 */
    private val maintenanceMutex = Mutex()

    /**
     * 当前媒体绑定：维护/恢复所需的**完整不可变快照**。
     *
     * 维护会跨越多个挂起点（等 reader close、IO 排空 writer、删文件、提交偏好），期间用户可能切歌、
     * 删源、移除队列或释放播放器。恢复动作只能基于这份快照（而不是"当时的全局 uri/key + 旧 media"），
     * 且恢复到播放器前必须先验证 [epoch] 仍是当前代次。
     */
    private data class MediaBinding(
        val media: MediaItem,
        val uri: String,
        val cacheKey: String?,
        val contentBytes: Long,
        val mode: DataSourceMode,
        val parallelEligible: Boolean,
        val epoch: Long,
    )

    /** 当前媒体的数据源模式：决定 reader 是否走缓存（direct 曲不得启动 writer，否则同曲双网络）。 */
    private enum class DataSourceMode {
        /** 只读已提交缓存 + 需求驱动，唯一的网络 owner 是 [prefetcher]。 */
        Cached,

        /** 直读远端（单曲超限或本地曲目），不读不写缓存。 */
        Direct,
    }

    @Volatile
    private var currentMode = DataSourceMode.Cached

    @Volatile
    private var currentParallelEligible = false

    private val prefetcher =
        SongPrefetcher(cache) { cancellation ->
            DataSource.Factory { SourceDataSource(library, sources, bufferingMonitor, cancellation) }
        }

    val player: ExoPlayer
        get() = instance ?: createPlayer().also { instance = it }

    init {
        processor.separation = separation
        processor.vocalCut = preferences.state.value.vocalCut
        processor.vocalStrength = preferences.state.value.vocalCutStrength
        _state.update { it.copy(vocalCut = processor.vocalCut, vocalStrength = processor.vocalStrength) }
        scope.launch {
            queue.collect { rows ->
                val id = _state.value.queueId
                if (id != null && rows.none { it.queueId == id }) {
                    loading?.cancel()
                    prefetchAllowed = false
                    cancelPrefetch()
                    retireSession()
                    bufferingMonitor.clearMedia()
                    clearCacheBinding()
                    instance?.stop()
                    instance?.clearMediaItems()
                    _state.update { PlaybackState(vocalCut = it.vocalCut, vocalStrength = it.vocalStrength) }
                }
                if (started && startRequest?.isActive != true && _state.value.queueId == null) {
                    rows.firstOrNull()?.let(::load) ?: run { started = false }
                }
            }
        }
    }

    private fun startPositionPolling(player: ExoPlayer) {
        if (positionPollingJob?.isActive == true) return
        positionPollingJob =
            scope.launch {
                while (player.isPlaying) {
                    separation.positionUs = player.currentPosition.coerceAtLeast(0) * 1000L
                    ensureSeparation()
                    val isBuffering =
                        (loading?.isActive == true) ||
                            (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady)
                    val speedBps = bufferingMonitor.sample()
                    val cached = currentCacheKey?.let { cache.cachedBytes(it, currentCacheBytes) } ?: 0L
                    _state.update {
                        it.copy(
                            playing = player.isPlaying,
                            buffering = isBuffering,
                            downloadBytesPerSec = speedBps,
                            cachedBytes = cached,
                            positionMs = player.currentPosition.coerceAtLeast(0),
                            durationMs = player.duration.takeIf { duration -> duration > 0 } ?: it.song?.durationMs ?: 0,
                            sampledAtNs = System.nanoTime(),
                            vocalStatus =
                                when {
                                    !it.vocalCut -> "原唱"
                                    processor.accompanimentActive && separation.window.chunks.isNotEmpty() -> "AI 消人声"
                                    else -> separation.message
                                },
                        )
                    }
                    delay(100)
                }
            }
    }

    private fun stopPositionPolling() {
        positionPollingJob?.cancel()
        positionPollingJob = null
    }

    fun start() {
        startRequest?.cancel()
        started = true
        startRequest =
            scope.launch {
                // 写入队列后立刻播放时，stateIn 可能尚未收到 Room 的新快照。
                val rows = library.queue().first()
                val row = rows.firstOrNull { it.queueId == _state.value.queueId } ?: rows.firstOrNull()
                if (row == null) {
                    started = false
                    _state.update { it.copy(error = "已点为空，请先点歌") }
                    return@launch
                }
                ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
                if (_state.value.queueId == row.queueId &&
                    _state.value.song != null &&
                    _state.value.error == null &&
                    instance?.playerError == null
                ) {
                    player.play()
                    ensurePrefetch()
                } else {
                    load(row)
                }
            }
    }

    fun togglePause() {
        if (started && (startRequest?.isActive == true || instance?.playWhenReady == true || loading?.isActive == true)) stop() else start()
    }

    fun seekBy(deltaMs: Long) {
        val p = instance ?: return
        seekTo(p.currentPosition + deltaMs)
    }

    /**
     * 拖动到任意位置：**不做时间→字节换算**。播放器真正读到的字节位置会通过只读数据源登记需求，
     * 唯一 owner 据此优先取该范围（必要时让出当前顺序下载），随后继续补全剩余空洞。
     */
    fun seekTo(positionMs: Long) {
        val p = instance ?: return
        bufferingMonitor.onSeek()
        _state.update { it.copy(downloadBytesPerSec = null) }
        val targetMs = positionMs.coerceIn(0, _state.value.durationMs.coerceAtLeast(0))
        stopSeparation()
        separation.positionUs = targetMs * 1000L
        performPlayerSeek {
            p.seekTo(targetMs)
        }
        ensureSeparation()
    }

    fun restart() {
        if (_state.value.song == null) return
        if (_state.value.error != null || instance?.playerError != null) {
            start()
        } else {
            started = true
            bufferingMonitor.onSeek()
            _state.update { it.copy(downloadBytesPerSec = null) }
            ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
            stopSeparation()
            separation.positionUs = 0L
            performPlayerSeek {
                player.seekTo(0)
                player.play()
            }
            ensurePrefetch()
            ensureSeparation()
        }
    }

    fun setVocalCut(enabled: Boolean) {
        preferences.vocalCut(enabled)
        processor.vocalCut = enabled
        _state.update { it.copy(vocalCut = enabled, vocalStatus = if (enabled) "消人声准备中" else "原唱") }
        if (enabled) {
            ensureSeparation()
        } else {
            separationSession?.retire()
            separationSession = null
            separation.stop(keepWindow = true)
            separationEpoch = -1L
        }
    }

    fun setVocalCutStrength(strength: Float) {
        preferences.vocalCutStrength(strength)
        processor.vocalStrength = strength
        _state.update { it.copy(vocalStrength = strength) }
    }

    fun next() {
        val id = _state.value.queueId ?: return
        startRequest?.cancel()
        started = true
        prefetchAllowed = false
        cancelPrefetch()
        retireSession()
        ContextCompat.startForegroundService(context, Intent(context, PlaybackService::class.java))
        // 等 Room 发出删除后的队列，再由 collect 选择下一首，避免读到旧快照重播当前歌曲。
        player.stop()
        loading?.cancel()
        bufferingMonitor.clearMedia()
        clearCacheBinding()
        _state.update { it.copy(playing = false, buffering = false, downloadBytesPerSec = null, downloadError = null) }
        scope.launch { library.removeFromQueue(id) }
    }

    fun stop() {
        if (!started) return
        started = false
        startRequest?.cancel()
        loading?.cancel()
        bufferingMonitor.onPauseOrStop()
        instance?.pause()
        _state.update { it.copy(playing = false, buffering = false, downloadBytesPerSec = null) }
        // 回填在暂停期间继续；若之前未启动（幂等保护会直接返回）
        ensurePrefetch()
    }

    fun sourceUnavailable(sourceId: Long) {
        if (_state.value.song?.sourceId != sourceId) return
        stopForSource("存储卷已移除，请重新连接后按播放重试")
    }

    fun sourceEdited(sourceId: Long): PlaybackSession? {
        if (_state.value.song?.sourceId != sourceId) return null
        val session = currentSession
        stopForSource("数据源已修改，请重新点播该歌曲")
        return session
    }

    /** 数据源被删除：停止对应播放并说明原因。 */
    fun sourceDeleted(sourceId: Long): PlaybackSession? {
        if (_state.value.song?.sourceId != sourceId) return null
        val session = currentSession
        stopForSource("数据源已删除")
        return session
    }

    /**
     * 丢弃指定歌曲的磁盘缓存。若传入了旧媒体会话（数据源编辑/删除），先等待其 reader 真正 close
     * 后再删除，避免 unlink 仍在读的文件；无关源失效不打断当前曲 writer。
     */
    suspend fun evictCache(
        keys: Collection<String>,
        session: PlaybackSession? = null,
    ) {
        if (keys.isEmpty()) return
        val affectsCurrent = _state.value.song?.let { SongCacheKey.keyFor(it.id, it.size, it.modifiedMs) in keys } == true
        if (affectsCurrent) {
            separationSuspended = true
            stopSeparation()
        }
        try {
            separation.evict(keys)
            val retired = session
            if (retired != null) {
                retired.retire()
                if (!retired.awaitAllClosed(readerCloseTimeoutMs)) {
                    throw IOException("旧缓存读取尚未退出，无法安全清理该数据源缓存")
                }
            }
            withContext(Dispatchers.IO) {
                // 同一维护窗口内"排空这些 key 的 writer → 隔离并等 reader 退出 → 删除"：
                // 先关全局准入，删除期间不会有新的 reader/writer 进入，也不会有"取消 A 后 B 已进入"的漏项。
                cache.beginMaintenanceWindow()
                try {
                    // 按 owner 身份+key 原子选择要取消的 writer：绝不"读到旧 key 之后又取消掉刚建立的新曲 writer"。
                    prefetcher.cancelKeysAndWait(keys)
                    // 隔离这些 key 后等真实 reader/writer 退出，再删除（期间新 reader 进不来）
                    if (!cache.evictExclusive(keys)) throw IOException("旧缓存仍在使用中，未删除该数据源缓存")
                } finally {
                    cache.endMaintenanceWindow()
                }
            }
        } finally {
            if (affectsCurrent) {
                separationSuspended = false
                ensureSeparation()
            }
        }
    }

    private fun stopForSource(message: String) {
        started = false
        startRequest?.cancel()
        loading?.cancel()
        prefetchAllowed = false
        cancelPrefetch()
        retireSession()
        bufferingMonitor.onError()
        instance?.stop()
        instance?.clearMediaItems()
        clearCacheBinding()
        _state.update {
            it.copy(
                playing = false,
                buffering = false,
                downloadBytesPerSec = null,
                cachedBytes = 0L,
                downloadError = null,
                error = message,
            )
        }
    }

    fun release() {
        stopPositionPolling()
        playerReleased = true
        started = false
        startRequest?.cancel()
        loading?.cancel()
        prefetchAllowed = false
        cancelAllPrefetch()
        retireSession()
        bufferingMonitor.clearMedia()
        instance?.release()
        instance = null
        clearCacheBinding()
        _state.update { PlaybackState(vocalCut = it.vocalCut, vocalStrength = it.vocalStrength) }
    }

    /** 磁盘缓存占用（字节）。 */
    fun cacheUsageBytes(): Long = cache.usedBytes()

    /**
     * 设置上限并立即落实。
     *
     * 整个过程遵循任务文档里的**统一维护协议**（第八轮）：关全局准入 → 排空既有 writer → 按媒体身份
     * 复核 → 处理会被删除的 reader → 回收 → 复核占用 → 提交偏好。每个挂起点返回后都重验代次
     * （[mediaEpoch]），代次变了就按**最新媒体**重做决策，绝不用旧快照覆盖新曲（A2），也绝不把未在
     * 新活动曲上落实的上限写进偏好（A3）。
     * - 当前曲（或没有活动曲）在新上限下仍可缓存：提交偏好、按新上限 trim、维持唯一 writer；
     * - 当前曲超限：退休会话→等 reader 真正 close→删该曲缓存→提交偏好→用**显式直读工厂**按该媒体
     *   自己的完整绑定重建；
     * - 任何失败出口（关闭超时、key 排空超时、删除异常、复核不通过）：不提交偏好，并按该媒体**当前**
     *   身份恢复模式/位置/播放态/有效 demand 与 writer，保留原始根因。
     */
    suspend fun setCacheMaxBytes(bytes: Long): CacheLimitOutcome {
        val normalized = DiskCachePolicy.normalizeMaxBytes(bytes)
        return withContext(Dispatchers.Main) {
            maintenanceMutex.withLock {
                separationSuspended = true
                stopSeparation()
                try {
                    applyCacheLimitLocked(normalized)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: IOException) {
                    // 删除/准入失败必须变成可读结果，不能让 UI 协程抛未捕获异常
                    CacheLimitOutcome.Rejected(e.message ?: "缓存上限未落实，请稍后重试")
                } catch (e: RuntimeException) {
                    // 索引/文件层的意外错误同样保留可读根因，不吞成“成功”
                    CacheLimitOutcome.Rejected(e.message ?: "缓存上限未落实（${e.javaClass.simpleName}）")
                } finally {
                    // 本次维护无论成功、拒绝、异常还是被取消，都停过全部 writer：
                    // 必须回到"当前媒体可继续"的状态，否则 cache-only reader 会没有 owner 可服务。
                    // 取消继续向上传播，这里只做有限的本地收敛。
                    convergeAfterStoppedOwner()
                    separationSuspended = false
                    ensureSeparation()
                }
            }
        }
    }

    /** 缩限维护主体（在 [maintenanceMutex] 内、主线程上下文）；失败以上抛 [IOException] 转可读结果。 */
    private suspend fun applyCacheLimitLocked(normalized: Long): CacheLimitOutcome {
        var attempt = 0
        while (attempt < MAX_MAINTENANCE_ATTEMPTS) {
            attempt++
            val epoch = mediaEpoch
            val binding = currentBinding(epoch)
            val p = instance
            val activeMedia = p != null && p.mediaItemCount > 0 && binding != null
            val overLimit = binding?.cacheKey != null && !DiskCachePolicy.isCacheable(binding.contentBytes, normalized)
            if (!overLimit || !activeMedia) {
                // 该媒体在新上限下仍可缓存（或没有活动曲）：一次维护窗口内
                // "排空全部既有 writer → 回收 → 复核占用 → （必要时）切换数据源 → 提交偏好"。
                // 播放器只能在主线程访问，位置/播放态在这里取值，窗口内不再触碰播放器。
                val positionNow = p?.currentPosition?.coerceAtLeast(0) ?: 0L
                val playNow = p?.playWhenReady ?: false
                var switchFailure: String? = null
                var modeSwitched = false
                cache.beginMaintenanceWindow()
                try {
                    val applied =
                        withContext(Dispatchers.IO) {
                            cache.reclaimWithinWindow(
                                limit = normalized,
                                // 额度是全局约束：必须排空**全部**现存 writer（含旧 key 上取消中、尚未退出的
                                // owner），否则它会在 trim 之后把尾片提交进去，报出假的 Applied。
                                drainOwner = { prefetcher.cancelAllAndWait(keepPending = false) },
                                stillValid = { mediaEpoch == epoch },
                            )
                        }
                    when (applied) {
                        LimitOutcome.MediaChanged -> continue // 等待期间换媒体：按新能源曲重新决策（偏好未改）
                        is LimitOutcome.Rejected -> return CacheLimitOutcome.Rejected(applied.reason)
                        LimitOutcome.Applied -> Unit
                    }
                    if (mediaEpoch != epoch) continue
                    val latest = currentBinding(epoch)
                    if (latest != null &&
                        latest.mode == DataSourceMode.Direct &&
                        latest.cacheKey != null &&
                        DiskCachePolicy.isCacheable(latest.contentBytes, normalized)
                    ) {
                        // 调高上限让当前直读曲重新可缓存：必须在窗口内先确认旧直读 reader 退出，
                        // 再用同一媒体快照重建 cache-only 数据源，否则要么用不上缓存，要么同曲双网络。
                        // 切换本身推进代次（等价于换了一次媒体绑定），因此下面的复核用新代次。
                        when (val switched = switchToCached(latest, positionNow, playNow, epoch)) {
                            ModeSwitchOutcome.Switched -> modeSwitched = true
                            // 等待期间换了媒体：按新能源曲重做决策，不得把本次结果当成“已落实”。
                            ModeSwitchOutcome.MediaChanged -> continue
                            is ModeSwitchOutcome.Failed -> switchFailure = switched.reason
                        }
                    }
                    if (switchFailure == null) {
                        if (mediaEpoch != epoch && !modeSwitched) continue
                        // 提交前最后一次按当前媒体复核：目标过时就绝不保存未落实的上限
                        val finalBinding = currentBinding(mediaEpoch)
                        // 没有活动媒体（已释放/已删源/无播放）就没有"当前曲落实"的问题：
                        // 上限是全局偏好，此时回收成功即可提交，绝不因此拒绝。
                        val stillCacheable =
                            finalBinding == null ||
                                finalBinding.cacheKey == null ||
                                DiskCachePolicy.isCacheable(finalBinding.contentBytes, normalized)
                        if (!stillCacheable) continue
                        cache.commitMaxBytes(normalized)
                    }
                } finally {
                    cache.endMaintenanceWindow()
                }
                if (switchFailure != null) return CacheLimitOutcome.Rejected(switchFailure)
                ensurePrefetch()
                return CacheLimitOutcome.Applied(false)
            }
            val media = binding.media
            val key = binding.cacheKey
            val contentBytes = binding.contentBytes
            val position = p.currentPosition.coerceAtLeast(0)
            val resumePlay = p.playWhenReady
            val session = currentSession
            // 超限曲：**先关全局准入**（此后没有新 reader/writer 能进入），再在同一窗口内
            // "停播放器/退休会话 → 等 reader 真正关闭 → 排空 writer → 删除其缓存 → 复核占用 → 提交偏好"。
            // 关闭在读/写的使用者集合（reader lease、writer owner）都在窗口内取得，因此不会出现
            // "取消 A 之后 B 已进入却漏掉 B"。
            var closed = true
            var failure: String? = null
            var handledExit = false
            cache.beginMaintenanceWindow()
            try {
                // 主线程只投递 stop + 作废旧会话（非阻塞中断底层网络）；这里不用 retireSession()：
                // 确认关闭之前媒体身份仍需保持，否则关闭超时的恢复会变成"从已失效身份重建"。
                p.stop()
                session?.retire()
                val applied =
                    withContext(Dispatchers.IO) {
                        cache.reclaimWithinWindow(
                            limit = normalized,
                            drainOwner = {
                                if (session != null) closed = session.awaitAllClosed(readerCloseTimeoutMs)
                                // 同样必须全局排空：额度窗口内不允许任何既有 writer（含旧 key 上取消中的）
                                // 在回收复核之后还能提交尾片。
                                prefetcher.cancelAllAndWait(keepPending = false)
                                if (closed && mediaEpoch == epoch) {
                                    cache.dropOverLimitActive(key, contentBytes, normalized)
                                }
                            },
                            stillValid = { mediaEpoch == epoch },
                        )
                    }
                when (applied) {
                    LimitOutcome.MediaChanged -> {
                        handledExit = true
                        continue
                    }
                    is LimitOutcome.Rejected -> failure = applied.reason
                    LimitOutcome.Applied -> if (!closed) failure = "当前曲缓存读取尚未退出，未更改上限；请稍后重试"
                }
                if (failure == null) {
                    if (mediaEpoch != epoch) {
                        handledExit = true
                        continue // IO 期间又换媒体：改用新媒体的绑定继续
                    }
                    cache.commitMaxBytes(normalized)
                }
                handledExit = true
            } catch (e: IOException) {
                if (mediaEpoch != epoch) {
                    handledExit = true
                    continue
                }
                failure = e.message ?: "缓存上限未落实，请稍后重试"
                handledExit = true
            } catch (e: RuntimeException) {
                if (mediaEpoch != epoch) {
                    handledExit = true
                    continue
                }
                // 删除/索引写入的意外错误同样不能把"已 stop 的媒体"丢在那里：恢复并保留根因
                failure = e.message ?: "缓存上限未落实，请稍后重试"
                handledExit = true
            } finally {
                cache.endMaintenanceWindow()
                // 若在此期间被取消（CancellationException），p.stop()/session.retire() 已执行；
                // 必须在关闭维护窗口之后按原媒体身份/模式原地收敛，不能留下已 stop + retired 的播放器。
                if (!handledExit && mediaEpoch == epoch) {
                    withContext(NonCancellable) {
                        restoreMedia(binding, position, resumePlay)
                    }
                }
            }
            if (failure != null) {
                // 所有失败出口（关闭超时、key 排空超时、删除异常、回收核不通过）都按该媒体**当前身份**
                // 恢复可读结果，保留原始根因；恢复动作在维护窗口关闭之后，避免恢复出的 reader 被窗口挡住。
                // **保留原模式**：超限曲原本靠 Direct 播放，未经迁移就换成 Cached 会因额度不允许 writer
                // 而必等缓存超时。
                if (mediaEpoch == epoch) {
                    restoreMedia(binding, position, resumePlay)
                }
                return CacheLimitOutcome.Rejected(failure)
            }
            // 恢复时仍保留该曲的 active 绑定（内容仍超上限 ⇒ isActiveCacheable()=false，不启动 writer），
            // 使用户之后调高上限时该曲的缓存能力可直接恢复，而不是必须重播（A3/A4）。
            restoreMedia(bindingFor(binding, media, DataSourceMode.Direct), position, resumePlay)
            return CacheLimitOutcome.Applied(true)
        }
        return CacheLimitOutcome.Rejected("媒体在缩限过程中持续切换，上限未落实；请重试")
    }

    /**
     * 停止 owner 后的**统一收尾**：所有"已经取消过 writer"的出口（成功/拒绝/异常/调用方取消）都必须经过这里。
     *
     * 恢复判断只看**当前**媒体状态：
     * - 新曲正在加载（load 在跑）：交给 load 自己的启动路径，绝不拿旧 uri/key 写错缓存；
     * - 媒体已换代/删源/释放：那些路径已把 [prefetchAllowed] 置 false 并清绑定，[ensurePrefetch] 会自行拒绝；
     * - 当前媒体仍活着：重启唯一 writer，使 cache-only reader 重新有 owner 可服务。
     *
     * 用 [NonCancellable]：调用方取消时仍要完成这段有限、本地的收敛，再让取消向外传播。
     */
    private suspend fun convergeAfterStoppedOwner() =
        withContext(NonCancellable) {
            if (loading?.isActive == true) return@withContext
            ensurePrefetch()
        }

    /** 手动清理磁盘缓存（保留当前活动曲），返回真实释放字节数。串行于其它额度维护。 */
    suspend fun clearCache(): Long =
        withContext(Dispatchers.Main) {
            maintenanceMutex.withLock {
                separationSuspended = true
                stopSeparation()
                val freed =
                    try {
                        withContext(Dispatchers.IO) {
                            val vocalFreed = separation.clear()
                            // 排空既有 writer 必须在清理窗口内完成：否则"取消 A 之后 B 才进入"的写入会被漏掉。
                            vocalFreed + cache.clear(drainOwner = { prefetcher.cancelAllAndWait(keepPending = false) })
                        }
                    } finally {
                        // 清理出口（成功/失败/调用方取消）已停过 writer：必须回到“当前媒体可继续”的状态，
                        // 否则一次取消的清理会让暂停回填永久停摆（之后没人再启动 writer）。
                        // 取消本身继续向上传播，不在这里吞掉。
                        convergeAfterStoppedOwner()
                        separationSuspended = false
                        ensureSeparation()
                    }
                freed
            }
        }

    private fun load(row: QueueRow) {
        loading?.cancel()
        prefetchAllowed = false
        cancelPrefetch()
        // 换歌立即作废旧会话并释放旧活动绑定：晚到的读/fd 仍被登记，缩限/删源可等待其真正退出。
        retireSession()
        clearCacheBinding()
        val loadToken = bufferingMonitor.prepareSongLoad()
        _state.update {
            PlaybackState(
                queueId = row.queueId,
                singer = row.singer,
                buffering = true,
                downloadBytesPerSec = null,
                vocalCut = it.vocalCut,
                vocalStrength = it.vocalStrength,
            )
        }
        loading =
            scope.launch {
                val song = library.song(row.songId)
                if (song == null) {
                    bufferingMonitor.clearMedia()
                    library.removeFromQueue(row.queueId)
                    return@launch
                }
                _state.update { it.copy(song = song, durationMs = song.durationMs ?: 0) }
                // 本地曲目无需磁盘缓存，只有远程源带版本标签并参与缓存与暂停回填；仅 WebDAV 启用两阶段并发多流
                val config = sources.config(song.sourceId)
                val remote = config !is SourceConfig.Local
                val parallelEligible = config is SourceConfig.WebDav
                val cacheTag = if (remote) SongCacheKey.version(song.size, song.modifiedMs) else null
                val uri = SourceDataSource.buildSongUri(song.id, loadToken, cacheTag)
                val key = SongCacheKey.describe(uri)?.key
                if (!cache.publishActiveSuspended(key, song.size)) return@launch
                currentUri = uri
                currentCacheKey = key
                currentCacheBytes = song.size
                currentParallelEligible = parallelEligible
                val media =
                    MediaItem
                        .Builder()
                        .setMediaId(row.queueId.toString())
                        .setUri(uri)
                        .setMimeType(if (song.format == "FLAC") MimeTypes.AUDIO_FLAC else MimeTypes.AUDIO_MPEG)
                        .setMediaMetadata(
                            MediaMetadata
                                .Builder()
                                .setTitle(song.title)
                                .setArtist(song.artist)
                                .build(),
                        ).build()
                bufferingMonitor.activateMedia(loadToken)
                val session = PlaybackSession()
                currentSession = session
                currentMediaItem = media
                currentDemand = PlaybackDemand(song.size)
                // 模式在开始播放时就确定：直读曲不启 writer（否则同曲双网络），
                // 调高上限后再按需切换为缓存读（见 setCacheMaxBytes）。
                currentMode =
                    if (remote && cacheKeyIsCacheable()) DataSourceMode.Cached else DataSourceMode.Direct
                // 绑定落定再次推进代次，使挂在 load() 期间的无活动曲维护一定重验最新媒体。
                mediaEpoch += 1L
                prefetchAllowed = true
                player.setMediaSource(
                    DefaultMediaSourceFactory(dataSourceFactoryFor(session, currentMode)).createMediaSource(media),
                )
                player.prepare()
                // 启动唯一网络 owner。播放器不等待就绪：它只读已提交缓存，缺数据时登记需求并等待，
                // 因此不存在"6 秒超时后 player 自建第二条网络"的窗口，首播延迟由首个分片提交时间决定。
                // 必须在 prepare() 之后：prepare 会清掉上一首的错误，否则重试同一首时 ensurePrefetch
                // 会因残留的 playerError 直接返回，既不下载也不报错，读者只能等到超时。
                ensurePrefetch()
                player.play()
            }
    }

    /**
     * 确保当前媒体的唯一网络 owner 在跑（正常播放与暂停期间都运行）。
     *
     * 不再有"等待 writer 就绪再 prepare"的 6 秒超时窗口：播放器的只读数据源结构上没有网络路径，
     * 它读到未提交字节时会登记需求并等待；owner 就绪与否只影响首片提交时间，不会造成第二条下载。
     *
     * @return owner 的首次 open 信号（测试/诊断用），未启动时为 null。
     */
    private fun ensurePrefetch(): CompletableDeferred<Unit>? {
        if (!prefetchAllowed || playerReleased) return null
        // 直读曲不得启动 writer：播放器此时自己就是网络读取者，writer 回填会让同一真实字节
        // 出现两个 owner（带宽被分摊、seek 绕过需求协调器）。
        if (currentMode != DataSourceMode.Cached) return null
        val p = player
        if (p.playerError != null) return null
        if (_state.value.error != null) return null
        if (_state.value.song == null) return null
        val uri = currentUri ?: return null
        val descriptor = SongCacheKey.describe(uri) ?: return null
        var demand = currentDemand ?: return null
        // 缓存被合法失效（手动清理/超限删除）后同一媒体仍在播放时，旧协调器已处于 finish/failure 终态：
        // 复用它启动 writer 只会拿不到目标、立刻报“缓存未完整提交”（注定失败的 writer）。
        // 这里按当前媒体快照重建一个**新的需求生命周期**，再启动唯一 owner。
        // 判据是"协调器已终态且缓存确实不完整"：正常播放/暂停时协调器都不在终态，不会无谓重建。
        if (demand.isFinished() && !cache.isFullyCached(descriptor.key, descriptor.contentBytes)) {
            val binding = currentBinding(mediaEpoch) ?: return null
            val position = instance?.currentPosition?.coerceAtLeast(0) ?: 0L
            val playWhenReady = instance?.playWhenReady ?: false
            restoreMedia(binding, position, playWhenReady)
            _state.update { it.copy(downloadError = null) }
            demand = currentDemand ?: return null
            if (demand.isFinished()) return null
        }
        // 单曲大于上限不缓存，否则会突破上限或写入后立即被淘汰
        if (!DiskCachePolicy.isCacheable(descriptor.contentBytes, cache.maxBytes)) return null
        if (!cache.isActiveCacheable()) return null
        // 必须按 demand 身份复用：同一 key 重播/重建会新建需求协调器，只看 key 会让旧 owner（已注定终态）
        // 挡住新 demand，使新协调器永远没人登记。
        if (prefetcher.isRunning(descriptor.key, demand)) return null
        // 旧 owner 的错误/完成回调不得污染同 key 的新会话：只认同一个需求协调器的结果。
        val ownerDemand = demand
        return prefetcher.start(
            scope = scope,
            uri = uri,
            key = descriptor.key,
            contentBytes = descriptor.contentBytes,
            demand = demand,
            allowParallel = currentParallelEligible,
            onFinished = { key ->
                _state.update { if (currentCacheKey == key && currentDemand === ownerDemand) it.copy(downloadError = null) else it }
            },
            onError = { key, message ->
                _state.update { if (currentCacheKey == key && currentDemand === ownerDemand) it.copy(downloadError = message) else it }
            },
        )
    }

    /**
     * 立即取消当前曲的回填（不等待），用于不可挂起的收尾路径。
     *
     * 只针对**当前曲的 key**：切歌/换源时新曲可能已经登记为 pending，全量取消会把它一起吞掉。
     * 释放播放器等确实要停掉全部写入的路径用 [cancelAllPrefetch]。
     */
    private fun cancelPrefetch(key: String? = currentCacheKey) {
        prefetcher.requestCancel(key)
    }

    /** 停掉所有回填（含排队请求）；只用于释放引擎/手动清理等全局操作。 */
    private fun cancelAllPrefetch() {
        prefetcher.requestCancel()
    }

    /** 分离器只消费同一 demand 的已提交缓存；远程直读曲不创建第二条网络连接。 */
    private fun ensureSeparation() {
        if (separationSuspended || !processor.vocalCut || !prefetchAllowed) return
        val durationUs = instance?.duration?.takeIf { it > 0 }?.times(1000L) ?: 0L
        if (separationEpoch == mediaEpoch) {
            separation.updateDuration(durationUs)
            return
        }
        val uri = currentUri ?: return
        val song = _state.value.song ?: return
        val demand = currentDemand ?: return
        stopSeparation()
        separationEpoch = mediaEpoch
        if (currentMode == DataSourceMode.Direct && currentCacheKey != null) {
            separation.unavailable("消人声不可用：歌曲超过播放缓存上限，请提高上限后重试")
            return
        }
        val session = PlaybackSession()
        separationSession = session
        val factory =
            if (currentMode == DataSourceMode.Cached) {
                cache.playbackDataSourceFactory(session, demand, currentCacheBytes, false, background = true) { cancellation ->
                    DataSource.Factory { SourceDataSource(library, sources, bufferingMonitor, cancellation) }
                }
            } else {
                directDataSourceFactoryFor(session)
            }
        separation.start(factory, uri, SongCacheKey.keyFor(song.id, song.size, song.modifiedMs), durationUs)
    }

    private fun stopSeparation() {
        separationSession?.retire()
        separationSession = null
        separation.stop()
        separationEpoch = -1L
    }

    private fun clearCacheBinding() {
        currentCacheKey = null
        currentCacheBytes = 0L
        currentMode = DataSourceMode.Direct
        currentParallelEligible = false
        cache.setActive(null, 0L)
    }

    /** 非阻塞作废当前媒体会话并立即失效身份：只中断底层网络，Media3 close 由加载线程完成。 */
    private fun retireSession() {
        stopSeparation()
        val session = currentSession
        currentSession = null
        currentDemand?.close()
        currentDemand = null
        // 代次推进必须与身份作废同一步：否则等待中的旧维护会看到"同一 session 已失效但代次未变"
        mediaEpoch += 1L
        // 媒体归属也一并失效：在途维护不得再拿它重建播放（删源/释放/切歌后都不该复活旧媒体）
        currentMediaItem = null
        session?.retire()
    }

    /** 当前媒体的完整绑定快照；代次不匹配或没有活动媒体时 null。 */
    private fun currentBinding(epoch: Long): MediaBinding? {
        if (mediaEpoch != epoch) return null
        val media = currentMediaItem ?: return null
        val uri = currentUri ?: return null
        return MediaBinding(
            media = media,
            uri = uri,
            cacheKey = currentCacheKey,
            contentBytes = currentCacheBytes,
            mode = currentMode,
            parallelEligible = currentParallelEligible,
            epoch = epoch,
        )
    }

    /** 用同一份媒体快照换一个数据源模式（不改 uri/key/size，不重新解析媒体）。 */
    private fun bindingFor(
        binding: MediaBinding,
        media: MediaItem,
        mode: DataSourceMode,
    ): MediaBinding = binding.copy(media = media, mode = mode)

    /** 当前绑定是否仍满足"远程源 + 带版本标签 + 单曲不超过上限"的可缓存条件。 */
    private fun cacheKeyIsCacheable(): Boolean {
        val key = currentCacheKey ?: return false
        return key.isNotEmpty() && DiskCachePolicy.isCacheable(currentCacheBytes, cache.maxBytes)
    }

    /**
     * 切换媒体数据源模式（不改 uri/key/大小/位置语义）：先退休并确认旧直读 reader 退出，
     * 再用同一媒体快照与该会话的**新**需求协调器重建缓存只读工厂，最后由调用方启动唯一 writer。
     *
     * 直读转缓存必须走这条路径：旧 MediaSource 捕获的是 SessionDirectDataSource，偏好变化不会改变它，
     * 若只 `ensurePrefetch()`，播放器继续直读网络、writer 同时回填，同一真实字节就有两个网络 owner。
     *
     * 三种结果必须区分（传给调用方）：成功换代 / 换媒体 / 真实失败（已恢复原可读状态）。
     */
    private suspend fun switchToCached(
        binding: MediaBinding,
        positionMs: Long,
        playWhenReady: Boolean,
        epoch: Long,
    ): ModeSwitchOutcome {
        val session = currentSession ?: return ModeSwitchOutcome.MediaChanged
        // 主线程只投递 stop 并中断 lease 的网络句柄；"等 reader 真正 close"放在 IO 上，
        // 不是在主线程阻塞轮询。
        var completed = false
        instance?.stop()
        session.retire()
        try {
            val closed = withContext(Dispatchers.IO) { session.awaitAllClosed(readerCloseTimeoutMs) }
            if (mediaEpoch != epoch) {
                completed = true
                return ModeSwitchOutcome.MediaChanged // 期间换媒体：绝不碰新曲
            }
            if (!closed) {
                // 直读 reader 未确认退出：恢复**该媒体**的直读可读状态，
                // 绝不能留下一个已 stop、没有数据源的播放器（那会把一次设限变成停播）。
                restoreMedia(bindingFor(binding, binding.media, DataSourceMode.Direct), positionMs, playWhenReady)
                completed = true
                return ModeSwitchOutcome.Failed("当前直读读取尚未退出，未更改上限；请稍后重试")
            }
            // 同一媒体快照 + 同一会话的新需求协调器重建缓存只读工厂；writer 由调用方随后启动。
            restoreMedia(bindingFor(binding, binding.media, DataSourceMode.Cached), positionMs, playWhenReady)
            completed = true
            return ModeSwitchOutcome.Switched
        } finally {
            if (!completed && mediaEpoch == epoch) {
                withContext(NonCancellable) {
                    restoreMedia(bindingFor(binding, binding.media, DataSourceMode.Direct), positionMs, playWhenReady)
                }
            }
        }
    }

    /**
     * 每个媒体源捕获同一个不可变会话与**该媒体的需求协调器**：
     * [DataSourceMode.Cached] 走"只读已提交缓存 + 需求登记"，[DataSourceMode.Direct] 直读远端。
     */
    private fun dataSourceFactoryFor(
        session: PlaybackSession?,
        mode: DataSourceMode,
    ): DataSource.Factory {
        val demand = currentDemand
        if (mode == DataSourceMode.Cached && demand != null) {
            return cache.playbackDataSourceFactory(
                session = session,
                demand = demand,
                contentBytes = currentCacheBytes,
                directOnly = false,
            ) { leaseCancellation ->
                DataSource.Factory { SourceDataSource(library, sources, bufferingMonitor, leaseCancellation) }
            }
        }
        return directDataSourceFactoryFor(session)
    }

    /**
     * 显式直读：结构上不经过磁盘缓存（不读不写）。
     *
     * 仍然挂一个 demand 对象：超限曲不能有 writer，但直读来源失败/取消仍要通过同一处收敛，
     * 因此这里不登记需求、也不会有 owner 服务它。
     */
    private fun directDataSourceFactoryFor(session: PlaybackSession?): DataSource.Factory =
        cache.playbackDataSourceFactory(
            session = session,
            demand = PlaybackDemand(0L),
            contentBytes = 0L,
            directOnly = true,
        ) { leaseCancellation ->
            DataSource.Factory { SourceDataSource(library, sources, bufferingMonitor, leaseCancellation) }
        }

    /**
     * 用**这份完整媒体绑定**（不是当次全局状态）重建播放，位置与播放状态来自该媒体自己的快照。
     *
     * [binding] 的模式决定数据源工厂：直读曲绝不写缓存，缓存曲保留需求协调器供 writer 提交。
     * 这里同时作废旧会话并推进代次，使任何在途维护/等待都按新代次重新判断。
     */
    private fun restoreMedia(
        binding: MediaBinding,
        positionMs: Long,
        playWhenReady: Boolean,
    ) {
        val p = instance ?: return
        retireSession()
        val session = PlaybackSession()
        currentSession = session
        currentMediaItem = binding.media
        currentUri = binding.uri
        currentCacheKey = binding.cacheKey
        currentCacheBytes = binding.contentBytes
        currentMode = binding.mode
        currentParallelEligible = binding.parallelEligible
        cache.setActive(binding.cacheKey, binding.contentBytes)
        // 该媒体的字节需求协调器也要重建：旧 demand 已随 retireSession 关闭，
        // 沿用会让恢复后的读者/owner 立刻看到"已取消"。
        currentDemand = PlaybackDemand(binding.contentBytes)
        mediaEpoch += 1L
        val factory = dataSourceFactoryFor(session, binding.mode)
        p.setMediaSource(DefaultMediaSourceFactory(factory).createMediaSource(binding.media))
        p.prepare()
        p.seekTo(positionMs)
        p.playWhenReady = playWhenReady
    }

    private inline fun performPlayerSeek(block: () -> Unit) {
        inEngineSeek = true
        try {
            block()
        } finally {
            inEngineSeek = false
        }
    }

    private fun createPlayer(): ExoPlayer {
        // 新播放器实例：清除上一会话的释放态，否则同进程 service 重建后回填永久失效
        playerReleased = false
        val renderers =
            object : DefaultRenderersFactory(context) {
                override fun buildAudioSink(
                    context: Context,
                    enableFloatOutput: Boolean,
                    enableAudioOutputPlaybackParams: Boolean,
                ): AudioSink {
                    val sink =
                        DefaultAudioSink
                            .Builder(context)
                            .setAudioProcessors(arrayOf(processor))
                            .setEnableFloatOutput(false)
                            .build()
                    return VocalAudioSink(sink, processor)
                }
            }.setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        // 音频专用缓冲门槛：起播 1.0s / 重缓冲 1.5s，配合首段 64KiB 即时提交与多流并发压低起播与 Seek 延迟
        val loadControl =
            DefaultLoadControl
                .Builder()
                .setBufferDurationsMs(
                    // minBufferMs =
                    30_000,
                    // maxBufferMs =
                    50_000,
                    // bufferForPlaybackMs =
                    1_000,
                    // bufferForPlaybackAfterRebufferMs =
                    1_500,
                ).setPrioritizeTimeOverSizeThresholds(true)
                .build()
        return ExoPlayer
            .Builder(context, renderers)
            .setLoadControl(loadControl)
            .setAudioAttributes(
                AudioAttributes
                    .Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                    .build(),
                true,
            ).setHandleAudioBecomingNoisy(true)
            .setWakeMode(C.WAKE_MODE_LOCAL)
            .build()
            .also { p ->
                p.addListener(
                    object : Player.Listener {
                        override fun onPlaybackStateChanged(playbackState: Int) {
                            val isBuffering =
                                (loading?.isActive == true) || (playbackState == Player.STATE_BUFFERING && p.playWhenReady)
                            val speed = bufferingMonitor.sample()
                            _state.update {
                                it.copy(
                                    playing = p.isPlaying,
                                    buffering = isBuffering,
                                    downloadBytesPerSec = speed,
                                )
                            }
                            if (playbackState == Player.STATE_ENDED) next()
                        }

                        override fun onIsPlayingChanged(isPlaying: Boolean) {
                            if (isPlaying) {
                                startPositionPolling(p)
                            } else {
                                stopPositionPolling()
                                _state.update {
                                    it.copy(
                                        playing = false,
                                        positionMs = p.currentPosition.coerceAtLeast(0),
                                        sampledAtNs = System.nanoTime(),
                                    )
                                }
                            }
                        }

                        override fun onPlayWhenReadyChanged(
                            playWhenReady: Boolean,
                            reason: Int,
                        ) {
                            if (playWhenReady) {
                                started = true
                            } else {
                                started = false
                                bufferingMonitor.onPauseOrStop()
                            }
                            val isBuffering =
                                (loading?.isActive == true) || (p.playbackState == Player.STATE_BUFFERING && playWhenReady)
                            val speed = bufferingMonitor.sample()
                            _state.update {
                                it.copy(
                                    playing = p.isPlaying,
                                    buffering = isBuffering,
                                    downloadBytesPerSec = speed,
                                )
                            }
                            // 回填在播放与暂停期间持续运行，不随播放状态启停
                        }

                        override fun onPositionDiscontinuity(
                            oldPosition: Player.PositionInfo,
                            newPosition: Player.PositionInfo,
                            reason: Int,
                        ) {
                            if (reason == Player.DISCONTINUITY_REASON_SEEK && !inEngineSeek) {
                                bufferingMonitor.onSeek()
                                _state.update { it.copy(downloadBytesPerSec = null) }
                                stopSeparation()
                                separation.positionUs = newPosition.positionMs.coerceAtLeast(0) * 1000L
                                ensureSeparation()
                            }
                        }

                        override fun onPlayerError(error: PlaybackException) {
                            started = false
                            prefetchAllowed = false
                            cancelPrefetch()
                            retireSession()
                            bufferingMonitor.onError()
                            val cause = generateSequence(error as Throwable) { it.cause }.filterIsInstance<IOException>().lastOrNull()
                            _state.update {
                                it.copy(
                                    playing = false,
                                    buffering = false,
                                    downloadBytesPerSec = null,
                                    error = cause?.message ?: error.errorCodeName,
                                )
                            }
                        }
                    },
                )
            }
    }
}
