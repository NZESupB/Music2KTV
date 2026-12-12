package com.music2ktv.data.vocal

import com.music2ktv.engine.vocal.VocalCacheKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

/** 删除无关数据源只能回收该源的分轨：不得清空整个目录，也不得动正在播放歌曲的分轨。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VocalStemEvictionTest {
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
        const val MODEL = "spleeter-2stems-fp16-sherpa-2.0.4-context-aligned-v2"
    }
}
