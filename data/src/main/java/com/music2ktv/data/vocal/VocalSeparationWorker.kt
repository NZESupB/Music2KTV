@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.vocal

import android.content.Context
import androidx.media3.datasource.DataSource
import com.music2ktv.engine.vocal.PcmResampler
import com.music2ktv.engine.vocal.VocalCacheKey
import com.music2ktv.engine.vocal.VocalChunkPlanner
import com.music2ktv.engine.vocal.VocalChunkPriority
import com.music2ktv.engine.vocal.VocalStemWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
) : VocalStemSource {
    companion object {
        const val SAMPLE_RATE = 44_100
        const val MODEL_VERSION = "spleeter-2stems-fp16-sherpa-2.0.4-context-aligned-v2"
    }

    override val planner = VocalChunkPlanner(blockFrames = 441_000)
    private val store = VocalStemStore(File(context.cacheDir, "vocal-stems"))
    private val models = VocalModelRepository(context)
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
    var message = "消人声准备中"
        private set

    fun start(
        factory: DataSource.Factory,
        uri: String,
        songKey: String,
        durationUs: Long,
    ) {
        stop()
        val token =
            synchronized(stateLock) {
                activeSongKey = songKey
                generation
            }
        val key = VocalCacheKey.fromSongKey(songKey, MODEL_VERSION)
        job =
            scope.launch(Dispatchers.IO) {
                try {
                    val modelDirectory =
                        models.ensureReady { bytes, total ->
                            publishMessage(token, if (total > 0) "消人声模型下载中 ${bytes * 100 / total}%" else "消人声模型下载中")
                        }
                    currentCoroutineContext().ensureActive()
                    IsolatedVocalSeparator.create(context, modelDirectory).use { engine ->
                        synchronized(stateLock) {
                            if (generation != token) {
                                engine.close()
                                throw CancellationException("分离代次已更换")
                            }
                            separator = engine
                        }
                        while (isActive) {
                            val total = durationUs.takeIf { it > 0 }?.let { VocalChunkPlanner.frameAtPositionUs(it, SAMPLE_RATE) }
                            val position = VocalChunkPlanner.frameAtPositionUs(positionUs.coerceAtLeast(0), SAMPLE_RATE)
                            val index = planner.indexAt(total?.let { minOf(position, it - 1) } ?: position, total)
                            val wanted = VocalChunkPriority.at(index)
                            for (next in wanted) {
                                currentCoroutineContext().ensureActive()
                                val latestPosition = VocalChunkPlanner.frameAtPositionUs(positionUs.coerceAtLeast(0), SAMPLE_RATE)
                                val latestIndex = planner.indexAt(total?.let { minOf(latestPosition, it - 1) } ?: latestPosition, total)
                                if (latestIndex != index) break
                                val chunk = planner.chunk(next, total) ?: continue
                                if (window.chunks.containsKey(next)) continue
                                publishMessage(token, "消人声准备中")
                                var samples = store.read(key, next)
                                if (samples == null) {
                                    val contextFrames = SAMPLE_RATE / 2
                                    val decodeStartFrame = maxOf(0L, chunk.startFrame - contextFrames)
                                    val decodeEndFrame = chunk.startFrame + chunk.frameCount + contextFrames
                                    val coroutine = currentCoroutineContext()
                                    val decoded =
                                        runInterruptible {
                                            VocalPcmDecoder.decode(
                                                factory,
                                                uri,
                                                decodeStartFrame * 1_000_000L / SAMPLE_RATE,
                                                decodeEndFrame * 1_000_000L / SAMPLE_RATE,
                                                isCancelled = { !coroutine.isActive },
                                            )
                                        }
                                    currentCoroutineContext().ensureActive()
                                    val interleaved =
                                        FloatArray(decoded.left.size * 2) {
                                            if (it % 2 == 0) decoded.left[it / 2] else decoded.right[it / 2]
                                        }
                                    val resampled = PcmResampler.resample(interleaved, decoded.sampleRate, SAMPLE_RATE)
                                    // 每块前后补上下文；整曲首块前补零，裁掉模型开头的高幅伪影。
                                    val leading = (chunk.startFrame - decodeStartFrame).toInt()
                                    val padded = FloatArray((chunk.frameCount + contextFrames * 2) * 2)
                                    resampled.copyInto(
                                        padded,
                                        (contextFrames - leading) * 2,
                                        endIndex = minOf(resampled.size, padded.size - (contextFrames - leading) * 2),
                                    )
                                    val left = FloatArray(padded.size / 2) { padded[it * 2] }
                                    val right = FloatArray(left.size) { padded[it * 2 + 1] }
                                    val result = engine.separate(left, right, SAMPLE_RATE)
                                    check(
                                        result.size == 2 && result.all { it.size >= contextFrames + chunk.frameCount },
                                    ) { "AI 输出未覆盖分块核心区" }
                                    currentCoroutineContext().ensureActive()
                                    samples =
                                        FloatArray(chunk.frameCount * 2) {
                                            val frame = contextFrames + it / 2
                                            if (it % 2 == 0) result[0][frame] else result[1][frame]
                                        }
                                    samples =
                                        synchronized(stateLock) {
                                            if (generation != token) throw CancellationException("分离代次已更换")
                                            store.write(key, next, samples)
                                        }
                                }
                                currentCoroutineContext().ensureActive()
                                synchronized(stateLock) {
                                    if (generation ==
                                        token
                                    ) {
                                        window =
                                            VocalStemWindow((window.chunks + (next to samples)).filterKeys { it in wanted }, total)
                                    }
                                }
                            }
                            delay(100)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (currentCoroutineContext().isActive) {
                        publishMessage(token, "消人声失败：${e.message ?: e.javaClass.simpleName}")
                    }
                } catch (e: LinkageError) {
                    if (currentCoroutineContext().isActive) publishMessage(token, "消人声不可用：原生推理库加载失败（${e.javaClass.simpleName}）")
                }
            }
    }

    fun stop(keepWindow: Boolean = false) {
        job?.cancel()
        job = null
        synchronized(stateLock) {
            generation++
            activeSongKey = null
            separator?.close()
            separator = null
            if (!keepWindow) window = VocalStemWindow()
            message = "消人声准备中"
        }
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
        synchronized(stateLock) {
            if (activeSongKey in songKeys) stop()
        }
        val keys = songKeys.map { VocalCacheKey.fromSongKey(it, MODEL_VERSION) }.toSet()
        return withContext(Dispatchers.IO) { store.clear(keys) }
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
