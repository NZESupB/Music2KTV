@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheSpan
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.RangeSupportAware
import com.music2ktv.data.source.WebDavHttpException
import com.music2ktv.engine.io.RandomAccessSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SongPrefetcherSeekTest {
    private lateinit var context: Context
    private lateinit var cache: PlaybackCache
    private lateinit var scope: CoroutineScope
    private var prefetcher: SongPrefetcher? = null

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.cacheDir.resolve("playback").deleteRecursively()
        cache = PlaybackCache(context, Preferences(context))
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        runBlocking { withTimeout(10_000L) { prefetcher?.cancelAllAndWait() } }
        scope.cancel()
        cache.simpleCache().release()
        context.cacheDir.resolve("playback").deleteRecursively()
    }

    @Test
    fun `auxiliary seek interrupts blocked primary then drains and fills entire song`() =
        runBlocking {
            val scenario = SeekScenario()
            val error = runScenario(scenario)
            assertNull(error)
            assertEquals(1, scenario.primaryInterruptions.get())
            assertTrue(scenario.seekRoundStarted.get())
            assertFullyCached(scenario)
        }

    @Test
    fun `repeated seeks after auxiliary preemption fill every earlier and later hole`() =
        runBlocking {
            val scenario = SeekScenario(repeatSeeks = true)
            assertNull(runScenario(scenario))
            assertTrue(scenario.openedPositions.containsAll(listOf(FIRST_SEEK, SECOND_SEEK, THIRD_SEEK)))
            assertFullyCached(scenario)
        }

    @Test
    fun `real upstream IO failure without cancellation still fails demand`() =
        runBlocking {
            val scenario = SeekScenario(failBeforeSeek = true)
            val error = runScenario(scenario)
            assertTrue("真实读取错误必须上报：$error", error?.contains("真实读取失败") == true)
            assertFalse(scenario.seekRoundStarted.get())
            assertDemandFailed(scenario.demand, "真实读取失败")
            assertMissingHolesUnlocked()
        }

    @Test
    fun `HTTP failure during seek cancellation is not treated as expected interruption`() =
        runBlocking {
            val scenario = SeekScenario(primaryFailure = WebDavHttpException(500, "真实 HTTP 500"))
            val error = runScenario(scenario)
            assertTrue("明确的服务端错误不能被取消掩盖：$error", error?.contains("真实 HTTP 500") == true)
            assertDemandFailed(scenario.demand, "真实 HTTP 500")
            assertMissingHolesUnlocked()
        }

    @Test
    fun `primary tail commit failure during seek remains fatal and releases holes`() =
        runBlocking {
            assertCommitFailureAt(FAST_START_FRAGMENT_BYTES)
        }

    @Test
    fun `auxiliary tail commit failure during seek remains fatal and drains blocked primary`() =
        runBlocking {
            assertCommitFailureAt(AUX_START)
        }

    private suspend fun assertCommitFailureAt(position: Long) {
        val failed = AtomicBoolean(false)
        val listener =
            object : Cache.Listener {
                override fun onSpanAdded(
                    cache: Cache,
                    span: CacheSpan,
                ) {
                    // 在真实 CacheDataSink.close -> SimpleCache.commitFile 内注入异常，覆盖提交错误分类。
                    if (span.position == position && failed.compareAndSet(false, true)) {
                        throw IOException("真实提交失败")
                    }
                }

                override fun onSpanRemoved(
                    cache: Cache,
                    span: CacheSpan,
                ) = Unit

                override fun onSpanTouched(
                    cache: Cache,
                    oldSpan: CacheSpan,
                    newSpan: CacheSpan,
                ) = Unit
            }
        cache.simpleCache().addListener(KEY, listener)
        try {
            val scenario = SeekScenario()
            val error = runScenario(scenario)
            assertTrue("必须命中真实提交路径", failed.get())
            assertTrue("提交异常必须上报：$error", error?.contains("真实提交失败") == true)
            assertFalse(scenario.seekRoundStarted.get())
            assertDemandFailed(scenario.demand, "真实提交失败")
            assertMissingHolesUnlocked()
        } finally {
            cache.simpleCache().removeListener(KEY, listener)
        }
    }

    private suspend fun runScenario(scenario: SeekScenario): String? {
        cache.setActive(KEY, SIZE.toLong())
        val terminal = CompletableDeferred<String?>()
        val writer =
            SongPrefetcher(
                cache = cache,
                auxStaggerDelayMs = 0L,
                phase2ThresholdBytes = FAST_START_FRAGMENT_BYTES,
                upstreamFor = { cancellation ->
                    DataSource.Factory { scenario.upstream(cancellation) }
                },
            )
        prefetcher = writer
        withTimeout(10_000L) {
            writer
                .start(
                    scope = scope,
                    uri = "ktv://song/42?load=1&v=${SIZE}x1",
                    key = KEY,
                    contentBytes = SIZE.toLong(),
                    demand = scenario.demand,
                    allowParallel = true,
                    onFinished = { terminal.complete(null) },
                    onError = { _, error -> terminal.complete(error) },
                ).await()
        }
        val error = withTimeout(20_000L) { terminal.await() }
        withTimeout(10_000L) { writer.cancelAllAndWait() }
        assertEquals("所有真实 key 准入必须释放", 0, cache.keyGates.activeCount(KEY))
        assertEquals("旧轮所有数据源必须由 owner 关闭", 0, scenario.firstRoundOpenCount.get())
        assertEquals("取消回调不能跨线程 close", 0, scenario.crossThreadCloses.get())
        return error
    }

    private fun assertFullyCached(scenario: SeekScenario) {
        assertTrue(cache.isFullyCached(KEY, SIZE.toLong()))
        assertEquals(SIZE.toLong(), cache.cachedBytes(KEY, SIZE.toLong()))
        assertArrayEquals(scenario.payload, cache.readCachedRange(KEY, 0L, SIZE))
        assertTrue(scenario.demand.isFinished())
        assertTrue(scenario.demand.awaitAvailable(FIRST_SEEK, 100L) { cache.availableAt(KEY, FIRST_SEEK) })
    }

    private fun assertDemandFailed(
        demand: PlaybackDemand,
        message: String,
    ) {
        val failure = runCatching { demand.awaitAvailable(FIRST_SEEK, 100L) { false } }.exceptionOrNull()
        assertTrue(failure is IOException && failure.message?.contains(message) == true)
    }

    private fun assertMissingHolesUnlocked() {
        for (start in listOf(0L, AUX_START, 2L * AUX_START)) {
            val missing = cache.firstMissing(KEY, start, start + AUX_START) ?: continue
            val hole = cache.lockWriteRange(KEY, missing, 1L)
            assertNotNull("失败排空后必须释放 hole：$missing", hole)
            if (hole != null) cache.unlockWriteRange(hole)
        }
    }

    private inner class SeekScenario(
        private val repeatSeeks: Boolean = false,
        private val failBeforeSeek: Boolean = false,
        private val primaryFailure: IOException = IOException("预期的底层读取取消"),
    ) {
        val payload = ByteArray(SIZE) { ((it * 31 + it / 65536) and 0xFF).toByte() }
        val demand = PlaybackDemand(SIZE.toLong())
        val primaryInterruptions = AtomicInteger()
        val firstRoundOpenCount = AtomicInteger()
        val crossThreadCloses = AtomicInteger()
        val seekRoundStarted = AtomicBoolean()
        val openedPositions = CopyOnWriteArrayList<Long>()
        private val primaryBlocked = CountDownLatch(1)
        private val primaryCancelled = CountDownLatch(1)
        private val nextSeekIssued = AtomicBoolean()
        private val lastSeekIssued = AtomicBoolean()
        private var firstCancellation: SourceCancellation? = null

        fun upstream(cancellation: SourceCancellation): DataSource {
            val firstRound =
                synchronized(this) {
                    if (firstCancellation == null) firstCancellation = cancellation
                    firstCancellation === cancellation
                }
            return object : BaseDataSource(true), RangeSupportAware {
                override val supportsRange: Boolean = true
                private var spec: DataSpec? = null
                private var position = 0L
                private var owner: Thread? = null
                private var firstRead = true
                private val handle =
                    object : RandomAccessSource {
                        override val length: Long = SIZE.toLong()

                        override fun read(
                            position: Long,
                            buffer: ByteArray,
                            offset: Int,
                            length: Int,
                        ): Int = error("测试仅通过 Media3 上游 read 读取")

                        override fun cancel() {
                            if (firstRound) primaryCancelled.countDown()
                        }
                    }

                override fun open(dataSpec: DataSpec): Long {
                    spec = dataSpec
                    position = dataSpec.position
                    owner = Thread.currentThread()
                    openedPositions += position
                    if (firstRound) {
                        firstRoundOpenCount.incrementAndGet()
                    } else if (position == FIRST_SEEK && seekRoundStarted.compareAndSet(false, true)) {
                        assertEquals("下一轮不能早于旧轮 close", 0, firstRoundOpenCount.get())
                        assertMissingHolesUnlocked()
                    }
                    cancellation.register(handle)
                    return dataSpec.length
                }

                override fun read(
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    val opened = checkNotNull(spec)
                    if (firstRound && opened.position == 0L && position >= 96L * 1024L) {
                        // 主流已提交 64KiB、保留 32KiB 尾片，然后确实阻塞在 read，无法自行发现 Seek。
                        primaryBlocked.countDown()
                        if (failBeforeSeek) throw IOException("真实读取失败")
                        assertTrue("辅助流必须取消阻塞主流", primaryCancelled.await(5L, TimeUnit.SECONDS))
                        primaryInterruptions.incrementAndGet()
                        throw primaryFailure
                    }
                    if (firstRound && opened.position > AUX_START && firstRead) {
                        assertTrue("额外辅助流必须随本轮取消", primaryCancelled.await(5L, TimeUnit.SECONDS))
                    }
                    if (firstRound && opened.position == AUX_START && firstRead) {
                        assertTrue("辅助流必须等主流进入阻塞 read", primaryBlocked.await(5L, TimeUnit.SECONDS))
                        if (!failBeforeSeek) demand.request(FIRST_SEEK)
                    }
                    if (cancellation.isCancelled) throw IOException("预期的底层读取取消")
                    if (!firstRound && repeatSeeks && firstRead) {
                        if (opened.position == FIRST_SEEK && nextSeekIssued.compareAndSet(false, true)) {
                            demand.request(SECOND_SEEK)
                        } else if (opened.position == SECOND_SEEK && lastSeekIssued.compareAndSet(false, true)) {
                            demand.request(THIRD_SEEK)
                        }
                    }
                    firstRead = false
                    val remaining = opened.position + opened.length - position
                    if (remaining <= 0L) return C.RESULT_END_OF_INPUT
                    val count = minOf(length.toLong(), remaining, 32L * 1024L).toInt()
                    System.arraycopy(payload, position.toInt(), buffer, offset, count)
                    position += count
                    return count
                }

                override fun getUri(): Uri? = spec?.uri

                override fun close() {
                    if (spec == null) return
                    if (owner !== Thread.currentThread()) crossThreadCloses.incrementAndGet()
                    cancellation.unregister(handle)
                    if (firstRound) firstRoundOpenCount.decrementAndGet()
                    spec = null
                }
            }
        }
    }

    private companion object {
        const val KEY = "song:auxiliary-seek"
        const val SIZE = 12 * 1024 * 1024
        const val AUX_START = 4L * 1024L * 1024L
        const val FIRST_SEEK = 2L * 1024L * 1024L
        const val SECOND_SEEK = 6L * 1024L * 1024L
        const val THIRD_SEEK = 1024L * 1024L
    }
}
