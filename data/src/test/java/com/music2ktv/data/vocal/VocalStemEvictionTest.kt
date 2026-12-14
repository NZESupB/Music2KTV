package com.music2ktv.data.vocal

import android.content.ContextWrapper
import androidx.media3.datasource.DataSource
import com.music2ktv.engine.io.SongCacheKey
import com.music2ktv.engine.vocal.VocalCacheKey
import com.music2ktv.engine.vocal.VocalChunkPlanner
import com.music2ktv.engine.vocal.VocalDecodeWindow
import com.music2ktv.engine.vocal.VocalModelBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger

/** 删除无关数据源只能回收该源的分轨：不得清空整个目录，也不得动正在播放歌曲的分轨。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VocalStemEvictionTest {
    @Test
    fun `replay uses exact decoded end without opening model or song source`() =
        runBlocking {
            val modelOpens = AtomicInteger()
            val sourceOpens = AtomicInteger()
            val context =
                object : ContextWrapper(RuntimeEnvironment.getApplication()) {
                    override fun getFilesDir(): File {
                        modelOpens.incrementAndGet()
                        error("命中时不得校验或下载模型")
                    }
                }
            val factory =
                DataSource.Factory {
                    sourceOpens.incrementAndGet()
                    error("命中时不得解码或访问网络")
                }
            val planner = VocalChunkPlanner(441_000)
            val store = VocalStemStore(File(context.cacheDir, "vocal-stems"))
            val cases =
                listOf(
                    15_001_600L to 340_172_000L,
                    4_851_000L to 110_027_000L,
                    352_815L to 8_000_000L,
                    1_323_000L to 30_000_000L,
                    441_015L to 10_000_000L,
                    441_000L to 10_027_000L,
                )
            for ((frames, durationUs) in cases) {
                val song = SongCacheKey.keyFor(42, frames, 900)
                val key = VocalCacheKey.fromSongKey(song, MODEL)
                val last = planner.indexAt(frames - 1, frames)
                val request = VocalDecodeWindow(requireNotNull(planner.chunk(last)))
                val decoded = frames - VocalChunkPlanner.frameAtPositionUs(request.startUs, 44_100)
                val reported = VocalModelBlock.playbackTotal(durationUs, null)
                val end = request.resolveTotal(reported, decoded.toInt(), 44_100, true)
                for (index in maxOf(0L, last - 1)..last) {
                    val chunk = requireNotNull(planner.chunk(index, end))
                    val confirmed = end.takeIf { index == last && frames != 441_000L }
                    store.write(key, index, FloatArray(chunk.frameCount * 2) { 0.25f }, confirmed)
                }
                if (frames == 441_000L) {
                    assertNull(store.verifiedEnd(key, planner))
                    assertEquals(0.25f, requireNotNull(store.reuseVerifiedTail(key, planner, frames) {}).last(), 0f)
                    assertEquals(frames, store.verifiedEnd(key, planner))
                }
                try {
                    for (initial in listOf(durationUs, 0L)) {
                        val worker = VocalSeparationWorker(context, this)
                        worker.positionUs = (frames - 1) * 1_000_000 / 44_100
                        try {
                            worker.start(factory, "ktv://song/42", song, initial)
                            withTimeout(5000) {
                                while (worker.window.chunks.size < minOf(2L, last + 1)) {
                                    check(!worker.message.contains("失败")) { worker.message }
                                    delay(10)
                                }
                            }
                            worker.updateDuration(durationUs)
                            delay(150)
                            assertEquals(frames, worker.window.totalFrames)
                            assertEquals(0.25f, worker.window.sample(frames - 1.0, 0, planner), 0f)
                            assertTrue(worker.window.sample(frames.toDouble(), 0, planner).isNaN())
                            assertEquals(0, modelOpens.get())
                            assertEquals(0, sourceOpens.get())
                        } finally {
                            worker.stop()
                        }
                    }
                } finally {
                    store.clear(setOf(key))
                }
            }
        }

    @Test
    fun `verified tail rejects truncation and is removed with song or LRU`() {
        val directory = File(RuntimeEnvironment.getApplication().cacheDir, "tail-eviction")
        val planner = VocalChunkPlanner(441_000)
        val store = VocalStemStore(directory, maxBytes = 64)
        val key = VocalCacheKey.fromSongKey("song", MODEL)
        val other = VocalCacheKey.fromSongKey("song", "another-model")
        val tail = requireNotNull(planner.chunk(0, 10))
        val samples = FloatArray(20) { 0.25f }
        store.write(key, 0, samples, 10L)
        assertEquals(10L, store.verifiedEnd(key, planner))
        assertNull(store.verifiedEnd(other, planner))
        assertNull(store.read(key, requireNotNull(planner.chunk(0, 11))))
        val file = directory.listFiles()!!.single()
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 4) }
        assertNull(store.verifiedEnd(key, planner))
        assertNull(store.read(key, tail))
        store.write(key, 0, samples, 10L)
        assertTrue(file.setLastModified(1000))
        store.write(other, 0, samples, 10L)
        assertNull(store.verifiedEnd(key, planner))
        assertEquals(10L, store.verifiedEnd(other, planner))
        assertEquals(48L, store.clear(setOf(other)))
        assertTrue(directory.listFiles()!!.isEmpty())
        assertThrows(CancellationException::class.java) {
            store.write(key, 0, samples, 10L) { throw CancellationException("已退休") }
        }
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun `corrected player duration replaces short memory and disk tail even on replay`() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val worker = VocalSeparationWorker(context, this)
            val store = VocalStemStore(File(context.cacheDir, "vocal-stems"))
            val song = SongCacheKey.keyFor(42, 4242, 900)
            val key = VocalCacheKey.fromSongKey(song, MODEL)
            val factory = DataSource.Factory { error("分轨应全部命中缓存") }
            val short = requireNotNull(worker.planner.chunk(1, 15L * 44_100))
            val full = requireNotNull(worker.planner.chunk(1, 30L * 44_100))
            store.write(key, 0, FloatArray(882_000) { 0.25f })
            store.write(key, 1, FloatArray(short.frameCount * 2) { -0.25f }, 15L * 44_100)
            assertNull(store.read(key, full))
            try {
                worker.start(factory, "ktv://song/42", song, 15_000_000)
                withTimeout(5000) {
                    while (worker.window.chunks.size < 2) delay(10)
                }
                assertEquals(-0.25f, worker.window.sample(14.0 * 44_100, 0, worker.planner), 0f)
                assertTrue(worker.window.sample(16.0 * 44_100, 0, worker.planner).isNaN())
                for (index in 1L..3L) {
                    val chunk = requireNotNull(worker.planner.chunk(index, 30L * 44_100))
                    store.write(key, index, FloatArray(chunk.frameCount * 2) { 0.25f })
                }
                worker.positionUs = 16_000_000
                worker.updateDuration(30_000_000)
                repeat(2) { attempt ->
                    if (attempt > 0) worker.start(factory, "ktv://song/42", song, 30_000_000)
                    withTimeout(5000) {
                        while (worker.window.chunks.size < 4) delay(10)
                    }
                    assertEquals(30L * 44_100, worker.window.totalFrames)
                    assertNull(store.read(key, short))
                    assertNull(store.verifiedEnd(key, worker.planner))
                    assertEquals(0.25f, worker.window.sample(16.0 * 44_100, 0, worker.planner), 0f)
                    assertEquals(0.25f, worker.window.sample(30.0 * 44_100 - 1, 1, worker.planner), 0f)
                }
            } finally {
                worker.stop()
                store.clear(setOf(key))
            }
        }

    @Test
    fun `unrelated source eviction preserves a running worker and cached playback`() =
        runBlocking {
            val context = RuntimeEnvironment.getApplication()
            val worker = VocalSeparationWorker(context, this)
            val store = VocalStemStore(File(context.cacheDir, "vocal-stems"))
            val playing = SongCacheKey.keyFor(7, 70, 80)
            val removed = SongCacheKey.keyFor(8, 90, 100)
            val playingKey = VocalCacheKey.fromSongKey(playing, MODEL)
            val removedKey = VocalCacheKey.fromSongKey(removed, MODEL)
            store.write(playingKey, 0, FloatArray(88_200) { 0.25f })
            store.write(removedKey, 0, FloatArray(4) { 0.5f })
            try {
                worker.start(DataSource.Factory { error("缓存命中不应启动解码") }, "ktv://song/7", playing, 1_000_000)
                withTimeout(2_000) {
                    while (worker.window.chunks.isEmpty()) delay(10)
                }
                val snapshot = worker.window
                assertEquals(8L, worker.evict(listOf(removed)))
                assertSame(snapshot, worker.window)
                assertEquals(0.25f, worker.window.sample(100.0, 1, worker.planner), 0f)
                assertEquals(176_400L, worker.evict(listOf(playing)))
                assertTrue(worker.window.chunks.isEmpty())
            } finally {
                worker.stop()
            }
        }

    @Test
    fun `retired write cannot commit a file after eviction`() {
        val root = File(RuntimeEnvironment.getApplication().cacheDir, "vocal-retired")
        val store = VocalStemStore(root)
        val key = VocalCacheKey.fromSongKey(SongCacheKey.keyFor(7, 70, 80), MODEL)
        assertThrows(CancellationException::class.java) {
            store.write(key, 0, FloatArray(4)) { throw CancellationException("切歌") }
        }
        assertTrue(root.listFiles()!!.isEmpty())
    }

    @Test
    fun `evicting one song keeps another song stems`() =
        runBlocking {
            val root = File(RuntimeEnvironment.getApplication().cacheDir, "vocal-stems-scope").apply { deleteRecursively() }
            val store = VocalStemStore(root)
            val first = VocalCacheKey.fromSongKey("ktv://song/1?v=10x20", MODEL)
            val second = VocalCacheKey.fromSongKey("ktv://song/2?v=30x40", MODEL)
            store.write(first, 0, FloatArray(4) { 0.25f })
            store.write(second, 0, FloatArray(4) { 0.5f })
            store.write(second, 1, FloatArray(4) { 0.5f })

            store.clear(setOf(second))

            assertTrue(File(root, "$first-0.pcm").exists())
            assertFalse(File(root, "$second-0.pcm").exists())
            assertFalse(File(root, "$second-1.pcm").exists())
        }

    @Test
    fun `worker eviction derives the same song key it wrote and leaves other songs`() =
        runBlocking {
            val worker = VocalSeparationWorker(RuntimeEnvironment.getApplication(), CoroutineScope(Dispatchers.Default))
            val directory = File(RuntimeEnvironment.getApplication().cacheDir, "vocal-stems")
            val store = VocalStemStore(directory)
            val playing = VocalCacheKey.fromSongKey("ktv://song/7?v=70x80", VocalSeparationWorker.MODEL_VERSION)
            val removed = VocalCacheKey.fromSongKey("ktv://song/8?v=90x100", VocalSeparationWorker.MODEL_VERSION)
            store.write(playing, 0, FloatArray(4) { 0.25f })
            store.write(removed, 0, FloatArray(4) { 0.25f })

            // 数据源 8 被删除：只按该源推导出的 key 回收，播放中的 7 不受影响。
            assertTrue(worker.evict(listOf("ktv://song/8?v=90x100")) > 0)

            assertTrue(File(directory, "$playing-0.pcm").exists())
            assertFalse(File(directory, "$removed-0.pcm").exists())
            // 手动全清才删除整个目录内容。
            assertTrue(worker.clear() > 0)
            assertFalse(File(directory, "$playing-0.pcm").exists())
        }

    private companion object {
        const val MODEL = VocalSeparationWorker.MODEL_VERSION
    }
}
