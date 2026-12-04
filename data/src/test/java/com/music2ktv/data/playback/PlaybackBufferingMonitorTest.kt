package com.music2ktv.data.playback

import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.source.FsEntry
import com.music2ktv.data.source.LocalFs
import com.music2ktv.data.source.SmbFs
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.SourceFs
import com.music2ktv.data.source.WebDavFs
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.CachedSource
import com.music2ktv.engine.io.RandomAccessSource
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class PlaybackBufferingMonitorTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.close()
    }

    @Test
    fun throttlesUiSamplingAndResetsAcrossPlaybackTransitions() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs },
                publishIntervalNs = 400_000_000L,
                tracker = tracker,
            )

        // 1) 未激活媒体或无远程会话时返回 null
        assertNull(monitor.syncState(false))
        val firstToken = monitor.prepareSongLoad()
        assertNull(monitor.syncState(true))
        monitor.activateMedia(firstToken)
        assertNull(monitor.syncState(true))

        val session1 = monitor.openRemoteSession(firstToken)!!
        assertNull(monitor.syncState(true))

        // 2) 在 400ms 发布节拍内逐包到达不会导致每次同步都变动 UI 数值
        nowNs = 100_000_000L
        val epoch1 = session1.beginReadCall()
        session1.recordBytes(epoch1, 8 * 1024)
        // t=0ms 时刚刚采样了 null，t=100ms 与 t=200ms 仍在 400ms 节拍窗口内，保持已发布值不变
        assertNull(monitor.syncState(true))
        nowNs = 200_000_000L
        session1.recordBytes(epoch1, 8 * 1024)
        assertNull(monitor.syncState(true))

        // 到达 400ms 采样点后公布速率
        nowNs = 400_000_000L
        session1.recordBytes(epoch1, 16 * 1024)
        val firstRate = monitor.syncState(true)
        assertNotNull(firstRate)
        assertTrue(firstRate!! > 0)

        // 3) seek 立即清零速率，新 read epoch 采样后恢复
        monitor.onSeek()
        assertNull(monitor.syncState(true))
        nowNs += 300_000_000L
        val epochAfterSeek = session1.beginReadCall()
        session1.recordBytes(epochAfterSeek, 32 * 1024)
        nowNs += 150_000_000L
        assertNotNull(monitor.syncState(true))

        // 4) 就绪或暂停立即隐藏速率并忽略后续读取
        assertNull(monitor.syncState(false))
        session1.recordBytes(epochAfterSeek, 64 * 1024)
        assertNull(monitor.syncState(false))

        // 5) 失败与换歌重置
        val secondToken = monitor.prepareSongLoad()
        monitor.activateMedia(secondToken)
        val session2 = monitor.openRemoteSession(secondToken)!!
        nowNs += 250_000_000L
        val epoch2 = session2.beginReadCall()
        session2.recordBytes(epoch2, 24 * 1024)
        nowNs += 200_000_000L
        assertNotNull(monitor.syncState(true))
        monitor.onError()
        assertNull(monitor.syncState(false))
    }

    @Test
    fun webDavThrottledPlaybackCountsNetworkBytesButExcludesCacheHitsPropfindCoverAndLocal() {
        val payload = ByteArray(48 * 1024) { (it % 251).toByte() }
        val baseUrl = server.url("/dav/").toString()

        // PROPFIND 列表不应产生播放下载字节
        server.enqueue(
            MockResponse
                .Builder()
                .code(207)
                .setHeader("Content-Type", "application/xml; charset=utf-8")
                .body(
                    """<?xml version="1.0" encoding="utf-8"?>
                    <D:multistatus xmlns:D="DAV:">
                    <D:response><D:href>/dav/song.mp3</D:href><D:propstat><D:prop>
                    <D:resourcetype/><D:getcontentlength>${payload.size}</D:getcontentlength>
                    </D:prop><D:status>HTTP/1.1 200 OK</D:status></D:propstat></D:response>
                    </D:multistatus>""",
                ).build(),
        )

        // 限速 32KB/s 的 WebDAV Range 响应（每 250ms 8KB）
        server.enqueue(
            MockResponse
                .Builder()
                .code(206)
                .setHeader("Content-Range", "bytes 0-${payload.size - 1}/${payload.size}")
                .throttleBody(8L * 1024L, 250, TimeUnit.MILLISECONDS)
                .body(okio.Buffer().write(payload))
                .build(),
        )

        // 模拟扫描/封面请求（未传回调）
        server.enqueue(
            MockResponse
                .Builder()
                .code(206)
                .setHeader("Content-Range", "bytes 0-127/${payload.size}")
                .body(okio.Buffer().write(payload, 0, 128))
                .build(),
        )

        val playbackCount = AtomicInteger(0)
        val monitor = PlaybackBufferingMonitor(publishIntervalNs = 0L)
        val token = monitor.prepareSongLoad()
        monitor.activateMedia(token)
        val session = monitor.openRemoteSession(token)!!
        val callEpoch = session.beginReadCall()

        val playbackFs =
            WebDavFs(
                SourceConfig.WebDav(baseUrl, null, null),
                onBytesRead = { bytes ->
                    playbackCount.addAndGet(bytes)
                    session.recordBytes(callEpoch, bytes)
                },
            )
        try {
            // 1) PROPFIND 扫描列表不计入
            playbackFs.list("")
            assertEquals(0, playbackCount.get())
            assertNull(monitor.syncState(true))

            // 2) 实际播放经过 CachedSource 读取限速网络流：计入字节且测出可读速率
            val cached = CachedSource(playbackFs.openRandomAccess("song.mp3", payload.size.toLong()))
            val firstRead = cached.readFully(0, 32 * 1024)
            assertEquals(32 * 1024, firstRead.size)
            val afterFirstRead = playbackCount.get()
            assertTrue("expected >= 32KB downloaded, got $afterFirstRead", afterFirstRead >= 32 * 1024)
            val measuredSpeed = monitor.syncState(true)
            assertNotNull(measuredSpeed)
            // 限速 32KB/s 下，测得速率应在合理范围内（不可能是无意义超高值）
            assertTrue("unexpected throttled rate $measuredSpeed", measuredSpeed!! in 5_000L..120_000L)

            // 3) 同一块内存命中不增加网络字节
            val countBeforeCacheHit = playbackCount.get()
            val cacheHit = cached.readFully(1024, 4096)
            assertEquals(4096, cacheHit.size)
            assertEquals(countBeforeCacheHit, playbackCount.get())

            // 4) 扫描/封面请求使用无回调的 WebDavFs，不影响播放下载统计
            WebDavFs(SourceConfig.WebDav(baseUrl, null, null)).use { coverFs ->
                coverFs.openRandomAccess("song.mp3", payload.size.toLong()).read(0, ByteArray(128), 0, 128)
            }
            assertEquals(countBeforeCacheHit, playbackCount.get())
        } finally {
            session.close()
            playbackFs.close()
        }

        // 5) 本地文件读取不应计入远程下载字节
        val tempDir = File(System.getProperty("java.io.tmpdir"), "m2k-local-meter-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val localFile = File(tempDir, "local.mp3").apply { writeBytes(payload) }
            val localMonitor = PlaybackBufferingMonitor(publishIntervalNs = 0L)
            val localToken = localMonitor.prepareSongLoad()
            localMonitor.activateMedia(localToken)
            LocalFs(tempDir).use { localFs ->
                val buf = ByteArray(4096)
                val read = localFs.openRandomAccess(localFile.name, payload.size.toLong()).read(0, buf, 0, buf.size)
                assertEquals(4096, read)
            }
            assertNull(localMonitor.syncState(true))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun remoteToLocalSwitchDiscardsLateRemoteReadsBeforeAndAfterMediaActivation() {
        val nowNs = AtomicLong(0L)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val payload = ByteArray(192 * 1024) { (it % 199).toByte() }
        val remoteConfig = SourceConfig.WebDav("http://127.0.0.1/dav/", null, null)
        val tempDir = File(System.getProperty("java.io.tmpdir"), "m2k-switch-local-${System.nanoTime()}").apply { mkdirs() }
        val localFile = File(tempDir, "local.mp3").apply { writeBytes(payload) }
        val localConfig = SourceConfig.Local(tempDir.absolutePath)

        val block1Started = CountDownLatch(1)
        val block1Release = CountDownLatch(1)
        val block1Finished = CountDownLatch(1)

        val remoteSong = testSong(id = 1L, sourceId = 10L, path = "remote.mp3", size = payload.size.toLong())
        val localSong = testSong(id = 2L, sourceId = 20L, path = localFile.name, size = payload.size.toLong())

        val remoteFsFactory = { onBytes: ((Int) -> Unit)? ->
            ControlledRemoteFs(
                data = payload,
                onBytes = onBytes,
                onBlockRead = { blockIndex ->
                    if (blockIndex == 1L) {
                        block1Started.countDown()
                        assertTrue(block1Release.await(5, TimeUnit.SECONDS))
                    }
                    nowNs.addAndGet(250_000_000L)
                },
            )
        }

        val executor = Executors.newSingleThreadExecutor()
        val sourceRemote = createTestSourceDataSource(remoteSong, localSong, remoteConfig, localConfig, remoteFsFactory, monitor)
        val sourceLocal = createTestSourceDataSource(remoteSong, localSong, remoteConfig, localConfig, remoteFsFactory, monitor)
        val stalePreSwitchRemote = createTestSourceDataSource(remoteSong, localSong, remoteConfig, localConfig, remoteFsFactory, monitor)
        try {
            // 1) 远程歌曲 1 开始播放并测速
            val token1 = monitor.prepareSongLoad()
            monitor.activateMedia(token1)
            sourceRemote.openRequest(SourceDataSource.buildSongUri(remoteSong.id, token1))
            val buf = ByteArray(16 * 1024)
            assertEquals(16 * 1024, sourceRemote.read(buf, 0, buf.size))
            nowNs.addAndGet(50_000_000L)
            assertNotNull(monitor.syncState(true))

            // 耗尽块 0 的内存缓存后，发起阻塞在块 1 的远程读取
            repeat(3) { assertEquals(16 * 1024, sourceRemote.read(buf, 0, buf.size)) }
            executor.submit {
                try {
                    sourceRemote.read(buf, 0, buf.size)
                } finally {
                    block1Finished.countDown()
                }
            }
            assertTrue(block1Started.await(5, TimeUnit.SECONDS))

            // 2) 切到下一首本地歌曲：load 在拿曲目阶段（未替换媒体前）必须立即关闭窗口并丢弃旧流后续回调
            val token2 = monitor.prepareSongLoad()
            assertNull(monitor.syncState(true))

            // 若旧媒体在替换前还尝试重新打开一次 SourceDataSource，也必须被拒绝且不建立测速会话
            stalePreSwitchRemote.openRequest(SourceDataSource.buildSongUri(remoteSong.id, token1))
            stalePreSwitchRemote.read(buf, 0, buf.size)
            stalePreSwitchRemote.close()
            assertNull(monitor.syncState(true))

            // 3) 本地歌曲 2 替换媒体并打开 LocalFs
            monitor.activateMedia(token2)
            sourceLocal.openRequest(SourceDataSource.buildSongUri(localSong.id, token2))
            assertEquals(16 * 1024, sourceLocal.read(buf, 0, buf.size))
            assertNull(monitor.syncState(true))

            // 4) 放行歌曲 1 的迟到远程读取（发生在已激活本地歌曲之后），不得污染本地歌曲速率
            block1Release.countDown()
            assertTrue(block1Finished.await(5, TimeUnit.SECONDS))
            nowNs.addAndGet(300_000_000L)
            assertNull(monitor.syncState(true))
        } finally {
            executor.shutdownNow()
            stalePreSwitchRemote.close()
            sourceLocal.close()
            sourceRemote.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun remoteToRemoteSwitchDiscardsLateOldReadAndMetersNewSong() {
        val nowNs = AtomicLong(0L)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val payload = ByteArray(192 * 1024) { (it % 211).toByte() }
        val remoteConfig = SourceConfig.WebDav("http://127.0.0.1/dav/", null, null)
        val song1 = testSong(id = 1L, sourceId = 10L, path = "song1.mp3", size = payload.size.toLong())
        val song2 = testSong(id = 3L, sourceId = 10L, path = "song3.mp3", size = payload.size.toLong())

        val song1Started = CountDownLatch(1)
        val song1Release = CountDownLatch(1)
        val song1Finished = CountDownLatch(1)

        val fsFactory = { onBytes: ((Int) -> Unit)? ->
            ControlledRemoteFs(
                data = payload,
                onBytes = onBytes,
                onBlockRead = { blockIndex ->
                    if (blockIndex == 0L && song1Started.count > 0) {
                        song1Started.countDown()
                        assertTrue(song1Release.await(5, TimeUnit.SECONDS))
                    }
                    nowNs.addAndGet(300_000_000L)
                },
            )
        }

        val source1 = createTestSourceDataSource(song1, song2, remoteConfig, remoteConfig, fsFactory, monitor)
        val source2 = createTestSourceDataSource(song1, song2, remoteConfig, remoteConfig, fsFactory, monitor)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val token1 = monitor.prepareSongLoad()
            monitor.activateMedia(token1)
            source1.openRequest(SourceDataSource.buildSongUri(song1.id, token1))
            val buf = ByteArray(16 * 1024)
            executor.submit {
                try {
                    source1.read(buf, 0, buf.size)
                } finally {
                    song1Finished.countDown()
                }
            }
            assertTrue(song1Started.await(5, TimeUnit.SECONDS))

            // 切歌到远程歌曲 2，先放行旧歌曲 1 的迟到读取并确认无采样值
            val token2 = monitor.prepareSongLoad()
            monitor.activateMedia(token2)
            song1Release.countDown()
            assertTrue(song1Finished.await(5, TimeUnit.SECONDS))
            assertNull(monitor.syncState(true))

            // 新歌曲 2 打开并读取后，正常统计新歌曲下载速率
            source2.openRequest(SourceDataSource.buildSongUri(song2.id, token2))
            assertEquals(16 * 1024, source2.read(buf, 0, buf.size))
            val rate = monitor.syncState(true)
            assertNotNull(rate)
            // 64KB / 300ms ≈ 218 KB/s
            assertTrue("unexpected song2 rate $rate", rate!! in 100_000L..400_000L)
        } finally {
            executor.shutdownNow()
            source2.close()
            source1.close()
        }
    }

    @Test
    fun sameSongSeekDiscardsLatePreSeekReadWhileContinuingUnreopenedCachedAndUncachedMetering() {
        val nowNs = AtomicLong(0L)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val payload = ByteArray(256 * 1024) { (it % 233).toByte() }
        val remoteConfig = SourceConfig.WebDav("http://127.0.0.1/dav/", null, null)
        val song = testSong(id = 1L, sourceId = 10L, path = "long.mp3", size = payload.size.toLong())

        val block1Started = CountDownLatch(1)
        val block1Release = CountDownLatch(1)
        val block1Finished = CountDownLatch(1)
        val fsReadCount = AtomicInteger(0)

        val fsFactory = { onBytes: ((Int) -> Unit)? ->
            ControlledRemoteFs(
                data = payload,
                onBytes = onBytes,
                onBlockRead = { blockIndex ->
                    fsReadCount.incrementAndGet()
                    when (blockIndex) {
                        0L -> nowNs.addAndGet(300_000_000L)
                        1L -> {
                            block1Started.countDown()
                            assertTrue(block1Release.await(5, TimeUnit.SECONDS))
                            nowNs.addAndGet(50_000_000L)
                        }
                        else -> nowNs.addAndGet(400_000_000L)
                    }
                },
            )
        }

        val source = createTestSourceDataSource(song, song, remoteConfig, remoteConfig, fsFactory, monitor)
        val reopenSource = createTestSourceDataSource(song, song, remoteConfig, remoteConfig, fsFactory, monitor)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val token = monitor.prepareSongLoad()
            monitor.activateMedia(token)
            source.openRequest(SourceDataSource.buildSongUri(song.id, token))
            val buf = ByteArray(16 * 1024)

            // 1) 首读 16KB 填充块 0（64KB），随后消费块 0 内剩余缓存
            assertEquals(16 * 1024, source.read(buf, 0, buf.size))
            assertNotNull(monitor.syncState(true))
            val readsAfterBlock0 = fsReadCount.get()
            repeat(3) { assertEquals(16 * 1024, source.read(buf, 0, buf.size)) }
            assertEquals(readsAfterBlock0, fsReadCount.get())

            // 2) 发起块 1 远程读取并阻塞；在途期间主线程执行 seek
            executor.submit {
                try {
                    source.read(buf, 0, buf.size)
                } finally {
                    block1Finished.countDown()
                }
            }
            assertTrue(block1Started.await(5, TimeUnit.SECONDS))

            monitor.onSeek(activateIfPlaying = true)
            assertNull(monitor.syncState(true))

            // 放行旧 pre-seek 读取：其 64KB 迟到字节必须被丢弃
            block1Release.countDown()
            assertTrue(block1Finished.await(5, TimeUnit.SECONDS))
            assertNull(monitor.syncState(true))

            // 3) 同一未重开 source 上：先命中的 CachedSource 内存块不触发网络也不产生虚假速率
            val readsBeforeCacheHit = fsReadCount.get()
            repeat(3) { assertEquals(16 * 1024, source.read(buf, 0, buf.size)) }
            assertEquals(readsBeforeCacheHit, fsReadCount.get())
            assertNull(monitor.syncState(true))

            // 4) 同一未重开 source 上继续读到未缓存块 2：新读取恢复正常测速
            assertEquals(16 * 1024, source.read(buf, 0, buf.size))
            assertTrue(fsReadCount.get() > readsBeforeCacheHit)
            val resumedRate = monitor.syncState(true)
            assertNotNull(resumedRate)
            // 64KB / 400ms ≈ 163 KB/s
            assertTrue("unexpected post-seek resumed rate $resumedRate", resumedRate!! in 80_000L..320_000L)

            // 5) 若 ExoPlayer 在 seek 后重开新 SourceDataSource（同媒体 token），关闭旧会话与新打开互不干扰
            monitor.onSeek(activateIfPlaying = true)
            reopenSource.openRequest(SourceDataSource.buildSongUri(song.id, token), startPosition = 192L * 1024L)
            // 旧 source 即使此前还没 close 也不会再入账；先 close 旧 source 不应关闭新会话
            source.close()
            assertEquals(16 * 1024, reopenSource.read(buf, 0, buf.size))
            assertNotNull(monitor.syncState(true))
        } finally {
            executor.shutdownNow()
            reopenSource.close()
            source.close()
        }
    }

    @Test
    fun pauseAndResumeWithoutReopenDiscardsPrePauseLateReadAndResumesMetering() {
        val nowNs = AtomicLong(0L)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val payload = ByteArray(192 * 1024) { (it % 197).toByte() }
        val remoteConfig = SourceConfig.WebDav("http://127.0.0.1/dav/", null, null)
        val song = testSong(id = 1L, sourceId = 10L, path = "pause.mp3", size = payload.size.toLong())

        val block0Started = CountDownLatch(1)
        val block0Release = CountDownLatch(1)
        val block0Finished = CountDownLatch(1)

        val fsFactory = { onBytes: ((Int) -> Unit)? ->
            ControlledRemoteFs(
                data = payload,
                onBytes = onBytes,
                onBlockRead = { blockIndex ->
                    if (blockIndex == 0L) {
                        block0Started.countDown()
                        assertTrue(block0Release.await(5, TimeUnit.SECONDS))
                        nowNs.addAndGet(50_000_000L)
                    } else {
                        nowNs.addAndGet(350_000_000L)
                    }
                },
            )
        }

        val source = createTestSourceDataSource(song, song, remoteConfig, remoteConfig, fsFactory, monitor)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val token = monitor.prepareSongLoad()
            monitor.activateMedia(token)
            source.openRequest(SourceDataSource.buildSongUri(song.id, token))
            val buf = ByteArray(64 * 1024)

            executor.submit {
                try {
                    source.read(buf, 0, buf.size)
                } finally {
                    block0Finished.countDown()
                }
            }
            assertTrue(block0Started.await(5, TimeUnit.SECONDS))

            monitor.onPauseOrStop()
            block0Release.countDown()
            assertTrue(block0Finished.await(5, TimeUnit.SECONDS))
            assertNull(monitor.syncState(false))

            // 同曲恢复后未重开 source 继续读取块 1，测速恢复
            assertNull(monitor.syncState(true))
            assertEquals(64 * 1024, source.read(buf, 0, buf.size))
            assertNotNull(monitor.syncState(true))
        } finally {
            executor.shutdownNow()
            source.close()
        }
    }

    @Test
    fun slowSmbWholeBlockThroughMonitorReportsTrueRateExcludesCacheHitsAndResetsOnSeek() {
        val nowNs = AtomicLong(0L)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val blockSize = 64 * 1024
        val totalSize = blockSize * 4L
        val smbConfig = SourceConfig.Smb("192.168.1.20", 445, "music", "", null, null, null)
        val song = testSong(id = 91L, sourceId = 3L, path = "/smb_slow.mp3", size = totalSize)

        var duringBlock0Checked = false
        var duringBlock1MidRate: Long? = null
        val source =
            SourceDataSource(
                loadSong = { id -> if (id == song.id) song else null },
                loadConfig = { smbConfig },
                openObservedFs = { config, observer ->
                    SmbFs(
                        config = config as SourceConfig.Smb,
                        readObserver = observer,
                        clockNs = { nowNs.get() },
                        readBlockOverride = { _, _, position, buffer, offset, length ->
                            when (position) {
                                0L -> {
                                    // 第 0 块尚未读完时推进 3s，UI 轮询必须为 null
                                    nowNs.addAndGet(3_000_000_000L)
                                    duringBlock0Checked = monitor.syncState(true) == null
                                    nowNs.addAndGet(1_000_000_000L)
                                }
                                else -> {
                                    // 第 1 块读到第 2.5s 时虽已超过默认 2s stallTimeout，仍在途维持 ~16 KB/s
                                    nowNs.addAndGet(2_500_000_000L)
                                    duringBlock1MidRate = monitor.syncState(true)
                                    nowNs.addAndGet(1_500_000_000L)
                                }
                            }
                            for (i in 0 until length) {
                                buffer[offset + i] = ((position + i) and 0xFF).toByte()
                            }
                            length
                        },
                    )
                },
                sessionOpener = monitor::openRemoteSession,
            )

        try {
            val token = monitor.prepareSongLoad()
            monitor.activateMedia(token)
            source.openRequest(SourceDataSource.buildSongUri(song.id, token))
            assertNull(monitor.syncState(true))

            // 读第 0 块头 1024B 触发 CachedSource 拉取整块 64 KiB（耗时 4s）
            val small = ByteArray(1024)
            assertEquals(1024, source.read(small, 0, small.size))
            assertTrue("expected null before first SMB block completed", duringBlock0Checked)
            val rateAfterBlock0 = monitor.syncState(true)!!
            assertEquals("16 KB/s", BufferingSpeedTracker.formatSpeed(rateAfterBlock0))
            assertEquals(16_384L, rateAfterBlock0)

            // 同块缓存命中不再触发底层 read，也不能污染速率；空转 2.5s 触发无在途停滞归 null
            assertEquals(1024, source.read(small, 0, small.size))
            nowNs.addAndGet(2_500_000_000L)
            assertNull(monitor.syncState(true))

            // 读完剩余缓存后触发第 1 块：先重新获得 1 块确认速率，再跨入第 2 块在途保持
            val restOfBlock0 = ByteArray(blockSize - 2048)
            assertEquals(restOfBlock0.size, source.read(restOfBlock0, 0, restOfBlock0.size))
            // 此处读第 1 块（4s）
            val block1Read = ByteArray(blockSize)
            assertEquals(blockSize, source.read(block1Read, 0, block1Read.size))
            assertEquals(16_384L, monitor.syncState(true))

            // 读第 2 块（耗时 4s），途中第 2.5s 采样仍应维持 16_384 B/s
            assertEquals(blockSize, source.read(block1Read, 0, block1Read.size))
            assertEquals(16_384L, duringBlock1MidRate)
            assertEquals(16_384L, monitor.syncState(true))

            // Seek 必须立刻清空已确认的 16 KB/s，且在就绪/暂停时彻底归空
            monitor.onSeek(activateIfPlaying = true)
            assertNull(monitor.syncState(true))
            assertNull(monitor.syncState(false))
        } finally {
            source.close()
        }
    }

    @Test
    fun smbReadStartedDuringPauseReturningAfterResumeIsDiscardedAndFreshReadResumesMetering() {
        val nowNs = AtomicLong(0L)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val blockSize = 64 * 1024
        val totalSize = blockSize * 2L
        val smbConfig = SourceConfig.Smb("192.168.1.20", 445, "music", "", null, null, null)
        val song = testSong(id = 92L, sourceId = 3L, path = "/smb_pause.mp3", size = totalSize)

        val pausedReadEntered = CountDownLatch(1)
        val releasePausedRead = CountDownLatch(1)
        val pausedReadFinished = CountDownLatch(1)

        val source =
            SourceDataSource(
                loadSong = { id -> if (id == song.id) song else null },
                loadConfig = { smbConfig },
                openObservedFs = { config, observer ->
                    SmbFs(
                        config = config as SourceConfig.Smb,
                        readObserver = observer,
                        clockNs = { nowNs.get() },
                        readBlockOverride = { _, _, position, buffer, offset, length ->
                            when (position) {
                                0L -> {
                                    pausedReadEntered.countDown()
                                    assertTrue(releasePausedRead.await(5, TimeUnit.SECONDS))
                                    // 暂停 3999ms 后恢复，恢复 1ms 后才返回（总共耗时 4s 的暂停块必须被完全丢弃）
                                    nowNs.addAndGet(1_000_000L)
                                }
                                else -> {
                                    // 恢复后在同一已打开源上发起的新块 1，实际网络耗时 4s -> 16_384 B/s
                                    nowNs.addAndGet(4_000_000_000L)
                                }
                            }
                            for (i in 0 until length) {
                                buffer[offset + i] = ((position + i) and 0xFF).toByte()
                            }
                            length
                        },
                    )
                },
                sessionOpener = monitor::openRemoteSession,
            )

        val executor = Executors.newSingleThreadExecutor()
        try {
            val token = monitor.prepareSongLoad()
            monitor.activateMedia(token)
            source.openRequest(SourceDataSource.buildSongUri(song.id, token))

            // 暂停：禁测期开始
            monitor.onPauseOrStop()
            assertNull(monitor.syncState(false))

            // 暂停期间发起真实 SourceDataSource -> CachedSource -> SmbFs 读块 0
            val buf = ByteArray(blockSize)
            executor.submit {
                try {
                    source.read(buf, 0, blockSize)
                } finally {
                    pausedReadFinished.countDown()
                }
            }
            assertTrue(pausedReadEntered.await(5, TimeUnit.SECONDS))
            nowNs.addAndGet(3_999_000_000L)

            // 同曲恢复计量（未重开流），随后 1ms 暂停期内发起的读才返回
            assertNull(monitor.syncState(true))
            releasePausedRead.countDown()
            assertTrue(pausedReadFinished.await(5, TimeUnit.SECONDS))

            // 停用前无效身份发起的读不得污染恢复窗口
            assertNull(monitor.syncState(true))

            // 在同一个已打开的 source 上恢复后重新发起块 1 读取：应准确测得 16_384 B/s
            assertEquals(blockSize, source.read(buf, 0, blockSize))
            assertEquals(16_384L, monitor.syncState(true))
        } finally {
            releasePausedRead.countDown()
            executor.shutdownNow()
            source.close()
        }
    }

    @Test
    fun staleInFlightSlowSmbBlockIsDiscardedOnSeekAndSongSwitch() {
        val nowNs = AtomicLong(0L)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val blockSize = 64 * 1024
        val smbConfig = SourceConfig.Smb("192.168.1.20", 445, "music", "", null, null, null)
        val smbSong = testSong(id = 92L, sourceId = 3L, path = "/smb_stale.mp3", size = blockSize * 2L)
        val tempDir = File(System.getProperty("java.io.tmpdir"), "m2k-smb-switch-${System.nanoTime()}").apply { mkdirs() }
        val localFile = File(tempDir, "local.mp3").apply { writeBytes(ByteArray(blockSize) { 7 }) }
        val localConfig = SourceConfig.Local(tempDir.absolutePath)
        val localSong = testSong(id = 93L, sourceId = 4L, path = localFile.name, size = blockSize.toLong())

        val block1Entered = CountDownLatch(1)
        val releaseBlock1 = CountDownLatch(1)
        val block1Done = CountDownLatch(1)
        val smbSource =
            SourceDataSource(
                loadSong = { id -> if (id == smbSong.id) smbSong else localSong },
                loadConfig = { sid -> if (sid == smbSong.sourceId) smbConfig else localConfig },
                openObservedFs = { cfg, obs ->
                    SmbFs(
                        config = cfg as SourceConfig.Smb,
                        readObserver = obs,
                        clockNs = { nowNs.get() },
                        readBlockOverride = { _, _, position, buffer, offset, length ->
                            if (position == 0L) {
                                nowNs.addAndGet(4_000_000_000L)
                            } else {
                                block1Entered.countDown()
                                assertTrue(releaseBlock1.await(5, TimeUnit.SECONDS))
                                nowNs.addAndGet(4_000_000_000L)
                            }
                            buffer.fill(3, offset, offset + length)
                            length
                        },
                    )
                },
                sessionOpener = monitor::openRemoteSession,
            )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val smbToken = monitor.prepareSongLoad()
            monitor.activateMedia(smbToken)
            smbSource.openRequest(SourceDataSource.buildSongUri(smbSong.id, smbToken))

            val buf = ByteArray(blockSize)
            assertEquals(blockSize, smbSource.read(buf, 0, buf.size))
            assertEquals(16_384L, monitor.syncState(true))

            executor.submit {
                try {
                    smbSource.read(buf, 0, buf.size)
                } finally {
                    block1Done.countDown()
                }
            }
            assertTrue(block1Entered.await(5, TimeUnit.SECONDS))

            // 切歌到本地并关闭旧媒体作用域：在途慢 SMB 块稍后完成也不得污染新本地曲目
            val localToken = monitor.prepareSongLoad()
            monitor.activateMedia(localToken)
            releaseBlock1.countDown()
            assertTrue(block1Done.await(5, TimeUnit.SECONDS))
            assertNull(monitor.syncState(true))
        } finally {
            releaseBlock1.countDown()
            executor.shutdownNow()
            smbSource.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun webDavIgnoredRange200SamplesRateDuringSkipBeforeTargetBytesAndExcludesCacheHit() {
        val baseUrl = server.url("/dav/").toString()
        val prefixBytes = 48 * 1024
        val targetBytes = 16 * 1024
        val payload = ByteArray(prefixBytes + targetBytes) { idx -> ((idx * 17) and 0xFF).toByte() }
        // 限速 32 KB/s 返回完整 HTTP 200（忽略 Range），逼使跳过前 48 KiB 耗时 ~1.5s
        server.enqueue(
            MockResponse
                .Builder()
                .code(200)
                .throttleBody(8L * 1024L, 250, TimeUnit.MILLISECONDS)
                .body(okio.Buffer().write(payload))
                .build(),
        )

        val nowNs = AtomicLong(0L)
        val totalReadCount = AtomicInteger(0)
        val prefixEnoughLatch = CountDownLatch(1)
        val finishSkipLatch = CountDownLatch(1)
        val monitor =
            PlaybackBufferingMonitor(
                clockNs = { nowNs.get() },
                publishIntervalNs = 0L,
                tracker = BufferingSpeedTracker(clockNs = { nowNs.get() }),
            )
        val token = monitor.prepareSongLoad()
        monitor.activateMedia(token)
        val session = monitor.openRemoteSession(token)!!
        val callEpoch = session.beginReadCall()
        val fs =
            WebDavFs(
                SourceConfig.WebDav(baseUrl, null, null),
                onBytesRead = { bytes ->
                    val cumulative = totalReadCount.addAndGet(bytes)
                    // 以与 mock throttle 对齐的模拟单调时间递增（每 8 KiB ~250ms），避免真实睡眠计时抖动
                    nowNs.addAndGet(250_000_000L * bytes / (8L * 1024L))
                    session.recordBytes(callEpoch, bytes)
                    if (cumulative in 16 * 1024 until prefixBytes) {
                        prefixEnoughLatch.countDown()
                        finishSkipLatch.await(5, TimeUnit.SECONDS)
                    }
                },
            )
        val executor = Executors.newSingleThreadExecutor()
        try {
            val cached = CachedSource(fs.openRandomAccess("ignored200.mp3", payload.size.toLong()))
            // 请求从 prefixBytes=48KiB 起读取 16KiB：在 CachedSource 块对齐下将从 offset 0 起或直接 48KiB 读，此处用直接 Source 验证 200 skip
            val direct = fs.openRandomAccess("ignored200.mp3", payload.size.toLong())
            val out = ByteArray(targetBytes)
            val future =
                executor.submit<Int> {
                    direct.read(prefixBytes.toLong(), out, 0, out.size)
                }

            assertTrue(prefixEnoughLatch.await(5, TimeUnit.SECONDS))
            // 尚未读到目标偏移字节，仅处于 200 skip 丢弃阶段：速率已经非 null 且接近真实 ~32 KB/s
            val speedDuringSkip = monitor.syncState(true)
            assertNotNull("expected non-null buffering speed during HTTP 200 prefix skip", speedDuringSkip)
            assertTrue("expected ~32 KB/s during skip, was $speedDuringSkip", speedDuringSkip!! in 20_000L..45_000L)

            finishSkipLatch.countDown()
            assertEquals(targetBytes, future.get(5, TimeUnit.SECONDS))
            assertEquals(prefixBytes + targetBytes, totalReadCount.get())
            assertTrue(out.contentEquals(payload.copyOfRange(prefixBytes, prefixBytes + targetBytes)))

            // 再通过 CachedSource 触发一次 206 缓存读取并验证同块缓存命中不增量字节
            server.enqueue(
                MockResponse
                    .Builder()
                    .code(206)
                    .setHeader("Content-Range", "bytes 0-${64 * 1024 - 1}/${payload.size}")
                    .body(okio.Buffer().write(payload, 0, 64 * 1024))
                    .build(),
            )
            assertEquals(1024, cached.readFully(0, 1024).size)
            val afterCacheFill = totalReadCount.get()
            assertEquals(1024, cached.readFully(512, 1024).size)
            assertEquals(afterCacheFill, totalReadCount.get())
        } finally {
            finishSkipLatch.countDown()
            executor.shutdownNow()
            session.close()
            fs.close()
        }
    }

    @Test
    fun parseSongRequestExtractsSongIdAndLoadTokenAndRejectsUnboundSessions() {
        assertEquals(42L to 9L, SourceDataSource.parseSongRequest(SourceDataSource.buildSongUri(42L, 9L)))
        assertEquals(42L to null, SourceDataSource.parseSongRequest("ktv://song/42"))
        assertNull(SourceDataSource.parseSongRequest("ktv://song/not-a-number?load=1"))

        val monitor = PlaybackBufferingMonitor(publishIntervalNs = 0L)
        assertNull(monitor.openRemoteSession(null))
        val token = monitor.prepareSongLoad()
        assertNull(monitor.openRemoteSession(token)) // activateMedia 前不可绑定
        monitor.activateMedia(token)
        assertNull(monitor.openRemoteSession(token - 1))
        monitor.openRemoteSession(token)!!.close()
    }

    private fun createTestSourceDataSource(
        songA: SongEntity,
        songB: SongEntity,
        configA: SourceConfig,
        configB: SourceConfig,
        remoteFsFactory: (((Int) -> Unit)?) -> SourceFs,
        monitor: PlaybackBufferingMonitor,
    ): SourceDataSource =
        SourceDataSource(
            loadSong = { id ->
                when (id) {
                    songA.id -> songA
                    songB.id -> songB
                    else -> null
                }
            },
            loadConfig = { sourceId ->
                if (sourceId == songA.sourceId) configA else configB
            },
            openFs = { config, onBytes ->
                when (config) {
                    is SourceConfig.Local -> LocalFs(File(config.rootPath))
                    else -> remoteFsFactory(onBytes)
                }
            },
            sessionOpener = monitor::openRemoteSession,
        )

    private fun testSong(
        id: Long,
        sourceId: Long,
        path: String,
        size: Long,
    ): SongEntity =
        SongEntity(
            id = id,
            sourceId = sourceId,
            path = path,
            size = size,
            modifiedMs = 1L,
            title = "Song $id",
            artist = "Artist",
            album = null,
            durationMs = 60_000L,
            format = "MP3",
            titleInitials = "S",
            artistInitials = "A",
            hasLyrics = false,
            coverOffset = null,
            coverLength = null,
            coverMime = null,
            addedAt = 1L,
        )

    private class ControlledRemoteFs(
        private val data: ByteArray,
        private val onBytes: ((Int) -> Unit)?,
        private val onBlockRead: (Long) -> Unit,
    ) : SourceFs {
        private val closed = AtomicBoolean(false)

        override fun list(path: String): List<FsEntry> = emptyList()

        override fun openRandomAccess(
            path: String,
            size: Long,
        ): RandomAccessSource =
            object : RandomAccessSource {
                override val length: Long get() = data.size.toLong()

                override fun read(
                    position: Long,
                    buffer: ByteArray,
                    offset: Int,
                    length: Int,
                ): Int {
                    if (closed.get() || position >= data.size) return -1
                    val blockIndex = position / (64 * 1024)
                    if (position % (64 * 1024) == 0L) {
                        onBlockRead(blockIndex)
                    }
                    val count = minOf(length.toLong(), data.size - position).toInt()
                    System.arraycopy(data, position.toInt(), buffer, offset, count)
                    onBytes?.invoke(count)
                    return count
                }
            }

        override fun close() {
            closed.set(true)
        }
    }
}
