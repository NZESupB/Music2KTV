@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.vocal

import android.content.Context
import androidx.media3.datasource.DataSource
import com.music2ktv.engine.vocal.VocalCacheKey
import com.music2ktv.engine.vocal.VocalChunkPlanner
import com.music2ktv.engine.vocal.VocalChunkPriority
import com.music2ktv.engine.vocal.VocalDecodeWindow
import com.music2ktv.engine.vocal.VocalModelBlock
import com.music2ktv.engine.vocal.VocalStemWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.File

/** 单一后台推理 owner；切歌只撤销任务，旧代次结果不得回写到新曲。 */
internal class VocalSeparationWorker(
    private val context: Context,
    private val scope: CoroutineScope,
    private val sharedClient: okhttp3.OkHttpClient =
        com.music2ktv.data.core.HttpClients
            .shared(),
) : VocalStemSource {
    companion object {
        const val SAMPLE_RATE = VocalModelBlock.SAMPLE_RATE
        const val MODEL_VERSION = "spleeter-2stems-fp16-sherpa-2.0.4-verified-core-v4"
    }

    override val planner = VocalChunkPlanner(blockFrames = 441_000)
    private val store = VocalStemStore(File(context.cacheDir, "vocal-stems"))
    private val models by lazy { VocalModelRepository(context, sharedClient) }
    private var job: Job? = null
    private var separator: IsolatedVocalSeparator? = null
    private var activeSongKey: String? = null
    private val stateLock = Any()
    private var generation = 0L

    @Volatile
    override var window = VocalStemWindow()
        private set

    @Volatile
    var positionUs = 0L

    @Volatile
    private var playerDurationUs = 0L

    fun updateDuration(durationUs: Long) {
        if (durationUs > 0L) playerDurationUs = durationUs
    }

    @Volatile
    var message = "消人声准备中"
        private set

    fun start(
        factory: DataSource.Factory,
        uri: String,
        songKey: String,
        durationUs: Long,
    ) {
        stop()
        playerDurationUs = durationUs
        val token =
            synchronized(stateLock) {
                activeSongKey = songKey
                generation
            }
        val key = VocalCacheKey.fromSongKey(songKey, MODEL_VERSION)
        job =
            scope.launch(Dispatchers.IO) {
                var engine: IsolatedVocalSeparator? = null
                val coroutine = currentCoroutineContext()
                var decoder: VocalPcmDecoder.Session? = null
                try {
                    var appliedDurationUs: Long? = null
                    var total: Long? = null
                    while (isActive) {
                        val duration = playerDurationUs
                        if (duration != appliedDurationUs) {
                            appliedDurationUs = duration
                            total = store.playbackTotal(key, planner, duration)
                            reviseWindow(token, total)
                        }
                        val index = currentIndex(total)
                        val wanted = VocalChunkPriority.at(index)
                        for (next in wanted) {
                            currentCoroutineContext().ensureActive()
                            if (duration != playerDurationUs || currentIndex(total) != index) break
                            val chunk = planner.chunk(next, total) ?: continue
                            if (window.chunks.containsKey(next)) continue
                            publishMessage(token, "消人声准备中")
                            var samples = store.read(key, chunk)
                            if (samples == null) {
                                val request = VocalDecodeWindow(checkNotNull(planner.chunk(next)))
                                val session = decoder ?: VocalPcmDecoder.Session(factory, uri) { !coroutine.isActive }.also { decoder = it }
                                val decoded =
                                    runInterruptible {
                                        session.decode(request.startUs, request.endUs)
                                    }
                                coroutine.ensureActive()
                                if (duration != playerDurationUs) break
                                total = request.resolveTotal(total, decoded.left.size, decoded.sampleRate, decoded.endOfStream)
                                reviseWindow(token, total)
                                val end = total?.takeIf { decoded.endOfStream && it <= chunk.startFrame + planner.blockFrames }
                                if (end != null) {
                                    samples = store.reuseVerifiedTail(key, planner, end) { coroutine.ensureActive() }
                                }
                                val actual = planner.chunk(next, total) ?: break
                                if (samples == null) {
                                    if (engine == null) {
                                        engine = openSeparator(token)
                                        if (duration != playerDurationUs || currentIndex(total) != index) break
                                    }
                                    val decodeWindow = VocalDecodeWindow(actual)
                                    val result =
                                        engine.separate(
                                            decodeWindow.input(decoded.left, decoded.sampleRate),
                                            decodeWindow.input(decoded.right, decoded.sampleRate),
                                            SAMPLE_RATE,
                                        )
                                    coroutine.ensureActive()
                                    if (duration != playerDurationUs) break
                                    samples = store.write(key, next, decodeWindow.core(result), end) { coroutine.ensureActive() }
                                }
                            }
                            currentCoroutineContext().ensureActive()
                            synchronized(stateLock) {
                                if (generation == token && duration == playerDurationUs) {
                                    window = VocalStemWindow((window.chunks + (next to samples)).filterKeys { it in wanted }, total)
                                }
                            }
                        }
                        delay(100)
                    }
                } catch (e: TimeoutCancellationException) {
                    if (currentCoroutineContext().isActive) publishMessage(token, "消人声失败：推理服务连接超时")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (currentCoroutineContext().isActive) {
                        publishMessage(token, "消人声失败：${e.message ?: e.javaClass.simpleName}")
                    }
                } catch (e: LinkageError) {
                    if (currentCoroutineContext().isActive) publishMessage(token, "消人声组件加载失败（${e.javaClass.simpleName}）")
                } finally {
                    try {
                        engine?.close()
                    } finally {
                        decoder?.close()
                    }
                }
            }
    }

    private suspend fun openSeparator(token: Long): IsolatedVocalSeparator {
        val directory =
            models.ensureReady { bytes, size ->
                val progress = if (size > 0) " ${bytes * 100 / size}%" else ""
                publishMessage(token, "消人声模型下载中$progress")
            }
        currentCoroutineContext().ensureActive()
        val created = IsolatedVocalSeparator.create(context, directory)
        val accepted =
            synchronized(stateLock) {
                if (generation != token) return@synchronized false
                separator = created
                message = "消人声准备中"
                true
            }
        if (!accepted) {
            created.close()
            throw CancellationException("分离代次已更换")
        }
        return created
    }

    private fun reviseWindow(
        token: Long,
        total: Long?,
    ) {
        synchronized(stateLock) {
            if (generation == token) window = window.withDuration(total, planner)
        }
    }

    private fun currentIndex(total: Long?): Long {
        val position = VocalChunkPlanner.frameAtPositionUs(positionUs.coerceAtLeast(0), SAMPLE_RATE)
        return planner.indexAt(total?.let { minOf(position, it - 1) } ?: position, total)
    }

    fun stop(keepWindow: Boolean = false) {
        job?.cancel()
        job = null
        val retired =
            synchronized(stateLock) {
                generation++
                activeSongKey = null
                if (!keepWindow) window = VocalStemWindow()
                message = "消人声准备中"
                separator.also { separator = null }
            }
        retired?.close()
    }

    fun unavailable(reason: String) {
        stop()
        message = reason
    }

    suspend fun clear(): Long {
        stop()
        return withContext(Dispatchers.IO) { store.clear() }
    }

    /** 删除无关源不会撤销当前分离；文件锁只覆盖短小的本地 IO。 */
    suspend fun evict(songKeys: Collection<String>): Long {
        if (synchronized(stateLock) { activeSongKey in songKeys }) stop()
        return withContext(Dispatchers.IO) {
            val keys = songKeys.mapTo(mutableSetOf()) { VocalCacheKey.fromSongKey(it, MODEL_VERSION) }
            store.clear(keys)
        }
    }

    private fun publishMessage(
        token: Long,
        text: String,
    ) {
        synchronized(stateLock) {
            if (generation == token) message = text
        }
    }
}
