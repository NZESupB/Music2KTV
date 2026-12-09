@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.RangeSupportAware
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceReadIntent
import com.music2ktv.data.source.WebDavFs
import com.music2ktv.data.source.WebDavHttpException
import com.music2ktv.engine.tags.CoverRef
import com.music2ktv.engine.tags.TagReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SongPrefetcherParallelTest {
    private lateinit var context: Context
    private lateinit var preferences: Preferences
    private lateinit var cache: PlaybackCache
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.cacheDir.resolve("playback").deleteRecursively()
        preferences = Preferences(context)
        cache = PlaybackCache(context, preferences)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        runCatching { cache.simpleCache().release() }
        context.cacheDir.resolve("playback").deleteRecursively()
    }

    @Test
    fun `parallel prefetch fills 8 MiB file with 3 non-overlapping streams and immediate 64KiB first commit`() =
        runBlocking {
            val size = 8 * 1024 * 1024 // 8 MiB -> 3 streams
            val payload = ByteArray(size) { ((it * 31) and 0xFF).toByte() }
            val openedRanges = CopyOnWriteArrayList<Pair<Long, Long>>()
            val key = "song:parallel-8m"
            val demand = PlaybackDemand(size.toLong())
            cache.setActive(key, size.toLong())

            val prefetcher =
                SongPrefetcher(
                    cache = cache,
                    upstreamFor = { _ ->
                        DataSource.Factory {
                            MemoryRangeDataSource(payload, supportsRange = true) { pos, len ->
                                openedRanges += (pos to len)
                            }
                        }
                    },
                    auxStaggerDelayMs = 5L,
                    phase2ThresholdBytes = 256L * 1024L,
                )

            val finished = AtomicBoolean(false)
            val errorRef = CopyOnWriteArrayList<String>()
            prefetcher
                .start(
                    scope = scope,
                    uri = "ktv://song/1?load=1&v=${size}x1",
                    key = key,
                    contentBytes = size.toLong(),
                    demand = demand,
                    allowParallel = true,
                    onFinished = { finished.set(true) },
                    onError = { _, msg -> errorRef += msg },
                ).await()

            withTimeout(15_000L) {
                while (!finished.get() && errorRef.isEmpty()) {
                    Thread.sleep(20)
                }
            }
            assertTrue("unexpected error: $errorRef", errorRef.isEmpty())
            assertTrue(cache.isFullyCached(key, size.toLong()))
            assertEquals("expected 3 parallel streams for 8 MiB hole", 3, openedRanges.size)

            // Verify fast-start first fragment is 64 KiB
            val firstSpan = cache.spanCovering(key, 0L)
            assertEquals(FAST_START_FRAGMENT_BYTES, firstSpan?.length)

            // Verify byte-exact content via CacheReadDataSource & readCachedRange
            val head = cache.readCachedRange(key, 0L, 128 * 1024)
            assertArrayEquals(payload.copyOfRange(0, 128 * 1024), head)
            val tail = cache.readCachedRange(key, (size - 64 * 1024).toLong(), 64 * 1024)
            assertArrayEquals(payload.copyOfRange(size - 64 * 1024, size), tail)
        }

    @Test
    fun `auxiliary 429 rate limit degrades gracefully to single stream without failing playback`() =
        runBlocking {
            val size = 6 * 1024 * 1024 // 6 MiB -> 3 streams
            val payload = ByteArray(size) { ((it * 17) and 0xFF).toByte() }
            val key = "song:degrade-429"
            val demand = PlaybackDemand(size.toLong())
            cache.setActive(key, size.toLong())
            val auxFailures = AtomicInteger(0)

            val prefetcher =
                SongPrefetcher(
                    cache = cache,
                    upstreamFor = { _ ->
                        DataSource.Factory {
                            MemoryRangeDataSource(
                                payload = payload,
                                supportsRange = true,
                                failCondition = { pos ->
                                    // Fail the first auxiliary request (pos > 0) with HTTP 429
                                    if (pos > 0L && auxFailures.compareAndSet(0, 1)) {
                                        throw WebDavHttpException(429, "WebDAV 服务器请求过于频繁（429）")
                                    }
                                },
                            )
                        }
                    },
                    auxStaggerDelayMs = 5L,
                    phase2ThresholdBytes = 256L * 1024L,
                )

            val finished = AtomicBoolean(false)
            val errorRef = CopyOnWriteArrayList<String>()
            prefetcher
                .start(
                    scope = scope,
                    uri = "ktv://song/2?load=1&v=${size}x1",
                    key = key,
                    contentBytes = size.toLong(),
                    demand = demand,
                    allowParallel = true,
                    onFinished = { finished.set(true) },
                    onError = { _, msg -> errorRef += msg },
                ).await()

            withTimeout(15_000L) {
                while (!finished.get() && errorRef.isEmpty()) {
                    Thread.sleep(20)
                }
            }
            assertTrue("429 on aux must degrade cleanly, got errors: $errorRef", errorRef.isEmpty())
            assertTrue("file must still finish caching via single-stream fallback", cache.isFullyCached(key, size.toLong()))
            assertEquals(1, auxFailures.get())
        }

    @Test
    fun `server ignoring Range (200 OK) suppresses auxiliary streams`() =
        runBlocking {
            val size = 6 * 1024 * 1024
            val payload = ByteArray(size) { (it and 0xFF).toByte() }
            val openedCount = AtomicInteger(0)
            val key = "song:no-range-200"
            val demand = PlaybackDemand(size.toLong())
            cache.setActive(key, size.toLong())

            val prefetcher =
                SongPrefetcher(
                    cache = cache,
                    upstreamFor = { _ ->
                        DataSource.Factory {
                            MemoryRangeDataSource(payload, supportsRange = false) { _, _ ->
                                openedCount.incrementAndGet()
                            }
                        }
                    },
                    auxStaggerDelayMs = 5L,
                    phase2ThresholdBytes = 256L * 1024L,
                )

            val finished = AtomicBoolean(false)
            prefetcher
                .start(
                    scope = scope,
                    uri = "ktv://song/3?load=1&v=${size}x1",
                    key = key,
                    contentBytes = size.toLong(),
                    demand = demand,
                    allowParallel = true,
                    onFinished = { finished.set(true) },
                ).await()

            withTimeout(15_000L) {
                while (!finished.get()) {
                    Thread.sleep(20)
                }
            }
            assertTrue(cache.isFullyCached(key, size.toLong()))
            // Primary finished [0..2MiB) (detecting 200 -> degrading), then 1 single-stream pass for remaining 4 MiB = 2 opens total (no aux streams!)
            assertEquals(2, openedCount.get())
        }

    @Test
    fun `cancelAllAndWait cleanly drains parallel streams and releases hole locks`() =
        runBlocking {
            val size = 8 * 1024 * 1024
            val payload = ByteArray(size) { (it and 0xFF).toByte() }
            val key = "song:cancel-parallel"
            val demand = PlaybackDemand(size.toLong())
            cache.setActive(key, size.toLong())

            val prefetcher =
                SongPrefetcher(
                    cache = cache,
                    upstreamFor = { cancellation ->
                        DataSource.Factory {
                            SlowRangeDataSource(payload, cancellation)
                        }
                    },
                    auxStaggerDelayMs = 5L,
                    phase2ThresholdBytes = 128L * 1024L,
                )

            prefetcher
                .start(
                    scope = scope,
                    uri = "ktv://song/4?load=1&v=${size}x1",
                    key = key,
                    contentBytes = size.toLong(),
                    demand = demand,
                    allowParallel = true,
                ).await()

            // Let parallel streams start then drain
            Thread.sleep(150)
            val drained = withTimeout(5_000L) { prefetcher.cancelAllAndWait() }
            assertTrue(drained)
            // After drain, keyGates and hole locks must be completely released so we can lock any remaining hole
            val missing = cache.firstMissing(key, 0L, size.toLong())
            if (missing != null) {
                val hole = cache.lockWriteRange(key, missing, 64L * 1024L)
                assertTrue("hole lock must be available after drain", hole != null)
                if (hole != null) cache.unlockWriteRange(hole)
            }
        }

    @Test
    fun `WebDavFs metadataMaxBytes fetches 518KiB cover in a single Range request`() {
        val coverOffset = 3_100L
        val coverLength = 518_509
        val totalSize = 600_000L
        val fileBytes = ByteArray(totalSize.toInt()) { ((it * 13) and 0xFF).toByte() }
        val rangeHeaders = CopyOnWriteArrayList<String>()

        val server = MockWebServer()
        server.dispatcher =
            object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val range = request.headers["Range"] ?: return MockResponse(code = 400)
                    rangeHeaders += range
                    val spec = range.removePrefix("bytes=").split('-')
                    val start = spec[0].toInt()
                    val end = spec[1].toInt().coerceAtMost(fileBytes.lastIndex)
                    val slice = fileBytes.copyOfRange(start, end + 1)
                    return MockResponse
                        .Builder()
                        .code(206)
                        .addHeader("Content-Range", "bytes $start-$end/${fileBytes.size}")
                        .body(Buffer().write(slice))
                        .build()
                }
            }
        server.start()
        try {
            val fs = WebDavFs(SourceConfig.WebDav(server.url("/dav/").toString(), null, null))
            fs.use {
                val cover =
                    it
                        .openRandomAccess(
                            path = "Alone.flac",
                            size = totalSize,
                            intent = SourceReadIntent.METADATA,
                            metadataMaxBytes = coverLength,
                        ).use { src ->
                            TagReader.readCover(src, CoverRef(coverOffset, coverLength, "image/jpeg"))
                        }
                assertEquals(coverLength, cover.size)
                assertArrayEquals(fileBytes.copyOfRange(coverOffset.toInt(), coverOffset.toInt() + coverLength), cover)
                assertEquals("518KiB cover must take exactly 1 Range request", 1, rangeHeaders.size)
                assertEquals("bytes=$coverOffset-${coverOffset + coverLength - 1}", rangeHeaders.single())
            }
        } finally {
            server.close()
        }
    }

    private class MemoryRangeDataSource(
        private val payload: ByteArray,
        override val supportsRange: Boolean?,
        private val failCondition: ((Long) -> Unit)? = null,
        private val onOpen: ((Long, Long) -> Unit)? = null,
    ) : BaseDataSource(false),
        RangeSupportAware {
        private var pos = 0L
        private var remaining = 0L
        private var uri: Uri? = null

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            failCondition?.invoke(dataSpec.position)
            pos = dataSpec.position
            remaining =
                if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                    payload.size - pos
                } else {
                    minOf(dataSpec.length, payload.size - pos)
                }
            onOpen?.invoke(pos, remaining)
            return remaining
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (remaining <= 0L) return C.RESULT_END_OF_INPUT
            val n = minOf(length.toLong(), remaining, 32 * 1024L).toInt()
            System.arraycopy(payload, pos.toInt(), buffer, offset, n)
            pos += n
            remaining -= n
            return n
        }

        override fun getUri(): Uri? = uri

        override fun close() {
            uri = null
        }
    }

    private class SlowRangeDataSource(
        private val payload: ByteArray,
        private val cancellation: SourceCancellation,
    ) : BaseDataSource(false),
        RangeSupportAware {
        override val supportsRange: Boolean = true
        private var pos = 0L
        private var remaining = 0L
        private var uri: Uri? = null

        override fun open(dataSpec: DataSpec): Long {
            uri = dataSpec.uri
            pos = dataSpec.position
            remaining =
                if (dataSpec.length == C.LENGTH_UNSET.toLong()) {
                    payload.size - pos
                } else {
                    minOf(dataSpec.length, payload.size - pos)
                }
            return remaining
        }

        override fun read(
            buffer: ByteArray,
            offset: Int,
            length: Int,
        ): Int {
            if (cancellation.isCancelled) throw IOException("cancelled")
            if (remaining <= 0L) return C.RESULT_END_OF_INPUT
            Thread.sleep(10)
            if (cancellation.isCancelled) throw IOException("cancelled")
            val n = minOf(length.toLong(), remaining, 32 * 1024L).toInt()
            System.arraycopy(payload, pos.toInt(), buffer, offset, n)
            pos += n
            remaining -= n
            return n
        }

        override fun getUri(): Uri? = uri

        override fun close() {
            uri = null
        }
    }
}
