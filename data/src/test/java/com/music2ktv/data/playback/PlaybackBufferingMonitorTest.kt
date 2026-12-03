package com.music2ktv.data.playback

import com.music2ktv.data.source.LocalFs
import com.music2ktv.data.source.SourceConfig
import com.music2ktv.data.source.WebDavFs
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.CachedSource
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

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

        // 1) 未进入缓冲或无样本返回 null
        assertNull(monitor.syncState(false))
        monitor.onSongLoad()
        assertNull(monitor.syncState(true))

        // 2) 在 400ms 发布节拍内逐包到达不会导致每次同步都变动 UI 数值
        nowNs = 100_000_000L
        monitor.onRemoteBytesRead(8 * 1024)
        // t=0ms 时刚刚采样了 null，t=100ms 与 t=200ms 仍在 400ms 节拍窗口内，保持已发布值不变
        assertNull(monitor.syncState(true))
        nowNs = 200_000_000L
        monitor.onRemoteBytesRead(8 * 1024)
        assertNull(monitor.syncState(true))

        // 到达 400ms 采样点后公布速率
        nowNs = 400_000_000L
        monitor.onRemoteBytesRead(16 * 1024)
        val firstRate = monitor.syncState(true)
        assertNotNull(firstRate)
        assertTrue(firstRate!! > 0)

        // 3) seek 立即清零速率，重新采样后恢复
        monitor.onSeek()
        assertNull(monitor.syncState(true))
        nowNs += 300_000_000L
        monitor.onRemoteBytesRead(32 * 1024)
        nowNs += 150_000_000L
        assertNotNull(monitor.syncState(true))

        // 4) 就绪或暂停立即隐藏速率并忽略后续读取
        assertNull(monitor.syncState(false))
        monitor.onRemoteBytesRead(64 * 1024)
        assertNull(monitor.syncState(false))

        // 5) 失败与换歌重置
        monitor.onSongLoad()
        nowNs += 250_000_000L
        monitor.onRemoteBytesRead(24 * 1024)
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
        monitor.onSongLoad()

        val playbackFs =
            WebDavFs(
                SourceConfig.WebDav(baseUrl, null, null),
                onBytesRead = { bytes ->
                    playbackCount.addAndGet(bytes)
                    monitor.onRemoteBytesRead(bytes)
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
            playbackFs.close()
        }

        // 5) 本地文件读取不应计入远程下载字节
        val tempDir = File(System.getProperty("java.io.tmpdir"), "m2k-local-meter-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            val localFile = File(tempDir, "local.mp3").apply { writeBytes(payload) }
            val localMonitor = PlaybackBufferingMonitor(publishIntervalNs = 0L)
            localMonitor.onSongLoad()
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
}
