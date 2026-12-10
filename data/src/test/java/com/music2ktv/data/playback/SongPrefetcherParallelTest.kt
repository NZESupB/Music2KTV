@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.settings.Preferences
import com.music2ktv.data.source.RangeSupportAware
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceReadIntent
import com.music2ktv.data.source.WebDavFs
import com.music2ktv.data.source.WebDavHttpException
import com.music2ktv.engine.io.SongCacheKey
import com.music2ktv.engine.tags.CoverRef
import com.music2ktv.engine.tags.TagReader
import kotlinx.coroutines.CompletableDeferred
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
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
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
import java.util.Random
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val MIB = 1024 * 1024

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
    fun `WebDAV 206 fetches each segment in a single disjoint GET`() {
        val step = 5 * MIB / 2
        verifyWebDavTransfer(8 * MIB, listOf(0 until step, step until 2 * step, 2 * step until 8 * MIB))
    }

    @Test
    fun `WebDAV 200 keeps the first response and consumes the full body only once`() {
        verifyWebDavTransfer(6 * MIB, listOf(0 until 2 * MIB), ignoresRange = true)
    }

    @Test
    fun `WebDAV 206 bounds both GETs around a previously committed cache span`() {
        val island = (MIB + 17) until (2 * MIB + 31)
        verifyWebDavTransfer(3 * MIB, listOf(0 until island.first, (island.last + 1) until 3 * MIB), cachedIsland = island)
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

    private fun verifyWebDavTransfer(
        size: Int,
        expectedRanges: List<IntRange>,
        ignoresRange: Boolean = false,
        cachedIsland: IntRange? = null,
    ) = runBlocking {
        val payload = ByteArray(size).also { Random(42).nextBytes(it) }
        val song =
            SongEntity(
                id = 1,
                sourceId = 1,
                path = "range.flac",
                size = size.toLong(),
                modifiedMs = 1,
                title = "Range",
                artist = null,
                album = null,
                durationMs = null,
                format = "FLAC",
                titleInitials = "R",
                artistInitials = "",
                hasLyrics = false,
                coverOffset = null,
                coverLength = null,
                coverMime = null,
                addedAt = 0,
            )
        val uri = SourceDataSource.buildSongUri(song.id, 1, SongCacheKey.version(song.size, song.modifiedMs))
        val key = SongCacheKey.keyFor(song.id, song.size, song.modifiedMs)
        cache.setActive(key, song.size)
        cachedIsland?.let { island ->
            val length = island.last + 1 - island.first
            val position = island.first.toLong()
            val hole = requireNotNull(cache.lockWriteRange(key, position, length.toLong()))
            try {
                val disk = cache.simpleCache()
                val file = disk.startFile(key, position, length.toLong())
                file.outputStream().use { it.write(payload, island.first, length) }
                disk.commitFile(file, length.toLong())
            } finally {
                cache.unlockWriteRange(hole)
            }
        }

        MockWebServer().use { server ->
            server.dispatcher =
                object : Dispatcher() {
                    override fun dispatch(request: RecordedRequest): MockResponse {
                        if (request.method != "GET" || request.url.encodedPath != "/dav/${song.path}") return MockResponse(code = 404)
                        if (ignoresRange) {
                            return MockResponse
                                .Builder()
                                .body(Buffer().write(payload))
                                .build()
                        }
                        val range = request.headers["Range"] ?: return MockResponse(code = 400)
                        val bounds = Regex("bytes=(\\d+)-(\\d+)").matchEntire(range)?.groupValues ?: return MockResponse(code = 416)
                        val start = bounds[1].toIntOrNull() ?: return MockResponse(code = 416)
                        val end = bounds[2].toIntOrNull() ?: return MockResponse(code = 416)
                        if (end !in start until size) return MockResponse(code = 416)
                        return MockResponse
                            .Builder()
                            .code(206)
                            .addHeader("Content-Range", "bytes $start-$end/$size")
                            .body(Buffer().write(payload, start, end - start + 1))
                            .build()
                    }
                }
            server.start()
            val config = SourceConfig.WebDav(server.url("/dav/").toString(), null, null)
            // 在 OkHttp 层统计正文的实际读取字节，能观测到 200 降级时被跳过的前缀。
            val bodyBytes = AtomicLong()
            val client =
                OkHttpClient
                    .Builder()
                    .eventListener(
                        object : EventListener() {
                            override fun responseBodyEnd(
                                call: Call,
                                byteCount: Long,
                            ) {
                                bodyBytes.addAndGet(byteCount)
                            }
                        },
                    ).build()
            val prefetcher =
                SongPrefetcher(
                    cache = cache,
                    upstreamFor = { cancellation ->
                        DataSource.Factory {
                            SourceDataSource(
                                loadSong = { id -> song.takeIf { it.id == id } },
                                loadConfig = { config },
                                openObservedFs = ObservedFsOpener { source, _ -> WebDavFs(source as SourceConfig.WebDav, client) },
                                cancellation = cancellation,
                            )
                        }
                    },
                    auxStaggerDelayMs = 0L,
                    phase2ThresholdBytes = 256L * 1024L,
                )
            try {
                val finished = CompletableDeferred<Unit>()
                withTimeout(15_000L) {
                    prefetcher
                        .start(
                            scope = scope,
                            uri = uri,
                            key = key,
                            contentBytes = song.size,
                            demand = PlaybackDemand(song.size),
                            allowParallel = true,
                            onFinished = { finished.complete(Unit) },
                            onError = { _, message -> finished.completeExceptionally(IOException(message)) },
                        ).await()
                    finished.await()
                }
                val requests = List(server.requestCount) { requireNotNull(server.takeRequest(1, TimeUnit.SECONDS)) }
                assertEquals(expectedRanges.size, requests.size)
                assertTrue(requests.all { it.method == "GET" })
                val expectedHeaders = expectedRanges.map { "bytes=${it.first}-${it.last}" }.sorted()
                assertEquals(expectedHeaders, requests.map { it.headers["Range"].orEmpty() }.sorted())
                val islandBytes = cachedIsland?.let { it.last.toLong() + 1 - it.first } ?: 0L
                assertEquals("实际消费的 HTTP 正文应当恰好覆盖缓存空洞", size - islandBytes, bodyBytes.get())
                assertArrayEquals(payload, cache.readCachedRange(key, 0L, size))
            } finally {
                prefetcher.cancelAllAndWait()
                client.connectionPool.evictAll()
                client.dispatcher.executorService.shutdown()
            }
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
