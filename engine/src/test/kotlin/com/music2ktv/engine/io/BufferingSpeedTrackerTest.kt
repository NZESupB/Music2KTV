package com.music2ktv.engine.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BufferingSpeedTrackerTest {
    @Test
    fun noSamplesOrInactiveReturnsNull() {
        var nowNs = 1_000_000_000L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })

        // 未进入缓冲：忽略字节且返回 null
        tracker.onBytesRead(65_536)
        assertNull(tracker.sampleBytesPerSecond())

        // 进入缓冲但尚无样本：返回 null
        tracker.setBuffering(true)
        assertNull(tracker.sampleBytesPerSecond())

        // 0 字节 / 负字节不计入
        tracker.onBytesRead(0)
        tracker.onBytesRead(-128)
        assertNull(tracker.sampleBytesPerSecond())
    }

    @Test
    fun measuresRecentBytesPerSecondUsingMonotonicClock() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        tracker.setBuffering(true)

        // 按 100 KB/s 节奏持续读取（每 100ms 10KB）
        repeat(10) { step ->
            nowNs = (step + 1) * 100_000_000L
            tracker.onBytesRead(10 * 1024)
        }
        val speed1s = tracker.sampleBytesPerSecond()!!
        assertEquals(102_400L, speed1s)

        // 加速到 2 MB/s 并运行 2.2s，滑窗应平滑丢弃早期 100KB/s 样本
        repeat(22) { step ->
            nowNs += 100_000_000L
            tracker.onBytesRead(200 * 1024)
        }
        val speedFast = tracker.sampleBytesPerSecond()!!
        assertTrue("expected ~2MB/s but was $speedFast", speedFast in 1_900_000L..2_200_000L)
    }

    @Test
    fun stallTimeoutClearsRateAndRecoversCleanly() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        tracker.setBuffering(true)

        nowNs = 200_000_000L
        tracker.onBytesRead(64 * 1024)
        nowNs = 400_000_000L
        tracker.onBytesRead(64 * 1024)
        assertTrue(tracker.sampleBytesPerSecond()!! > 0)

        // 停滞 >= 2s 后应重置为 null
        nowNs += BufferingSpeedTracker.DEFAULT_STALL_TIMEOUT_NS
        assertNull(tracker.sampleBytesPerSecond())

        // 停滞恢复后按新突发重新计量，不被停滞期拉低
        nowNs += 500_000_000L
        tracker.onBytesRead(50 * 1024)
        nowNs += 250_000_000L
        tracker.onBytesRead(50 * 1024)
        val recovered = tracker.sampleBytesPerSecond()!!
        assertTrue("expected >= 200KB/s after recovery, was $recovered", recovered >= 200_000L)
    }

    @Test
    fun seekReadyPauseSongChangeAndResetClearSamples() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        tracker.setBuffering(true)

        nowNs = 300_000_000L
        tracker.onBytesRead(64 * 1024)
        assertTrue(tracker.sampleBytesPerSecond() != null)

        // seek：清除旧样本但仍保持活跃以统计新位置缓冲
        tracker.resetForSeek()
        assertNull(tracker.sampleBytesPerSecond())
        nowNs += 300_000_000L
        tracker.onBytesRead(32 * 1024)
        assertTrue(tracker.sampleBytesPerSecond() != null)

        // 就绪 / 暂停（setBuffering(false)）：清空并忽略后续预读字节
        tracker.setBuffering(false)
        assertNull(tracker.sampleBytesPerSecond())
        nowNs += 100_000_000L
        tracker.onBytesRead(128 * 1024)
        assertNull(tracker.sampleBytesPerSecond())

        // 换歌 / 失败（reset）：清空并保持未激活
        tracker.setBuffering(true)
        nowNs += 200_000_000L
        tracker.onBytesRead(32 * 1024)
        assertTrue(tracker.sampleBytesPerSecond() != null)
        tracker.reset()
        assertNull(tracker.sampleBytesPerSecond())
        tracker.onBytesRead(32 * 1024)
        assertNull(tracker.sampleBytesPerSecond())
    }

    @Test
    fun formatSpeedProducesReadableKbAndMbStrings() {
        assertEquals("", BufferingSpeedTracker.formatSpeed(0L))
        assertEquals("", BufferingSpeedTracker.formatSpeed(-100L))
        assertEquals("0.1 KB/s", BufferingSpeedTracker.formatSpeed(50L))
        assertEquals("0.5 KB/s", BufferingSpeedTracker.formatSpeed(512L))
        assertEquals("2.5 KB/s", BufferingSpeedTracker.formatSpeed(2560L))
        assertEquals("48 KB/s", BufferingSpeedTracker.formatSpeed(48L * 1024L))
        assertEquals("512 KB/s", BufferingSpeedTracker.formatSpeed(512L * 1024L))
        assertEquals("1.5 MB/s", BufferingSpeedTracker.formatSpeed((1.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun slowWholeBlockReadsReportActualRateAndHoldWhileNextBlockInFlight() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        tracker.setBuffering(true)

        // 首块 64 KiB 尚未返回前（~4s）必须返回 null，不能凭空伪造中间速率
        tracker.setBlockingReadInFlight(true)
        for (probeMs in listOf(0L, 1_000L, 2_500L, 3_900L)) {
            nowNs = probeMs * 1_000_000L
            assertNull("expected null before first block returns at ${probeMs}ms", tracker.sampleBytesPerSecond())
        }

        // 第 1 块耗时 4.0s 返回 65_536 B：实际速率为 16_384 B/s，绝不应按 250ms 最小窗虚高成 ~256 KB/s
        nowNs = 4_000_000_000L
        tracker.onTimedBytesRead(bytes = 65_536, elapsedNs = 4_000_000_000L)
        tracker.setBlockingReadInFlight(false)
        assertEquals(16_384L, tracker.sampleBytesPerSecond())

        // 紧接着第 2 块开始阻塞读取（4.0s..8.0s），即使超过 2s 常规停滞阈值仍应稳态维持 16 KB/s
        tracker.setBlockingReadInFlight(true)
        for (probeMs in listOf(4_400L, 5_200L, 6_000L, 7_600L)) {
            nowNs = probeMs * 1_000_000L
            assertEquals("expected steady 16 KB/s during in-flight block 2 at ${probeMs}ms", 16_384L, tracker.sampleBytesPerSecond())
        }

        nowNs = 8_000_000_000L
        tracker.onTimedBytesRead(bytes = 65_536, elapsedNs = 4_000_000_000L)
        tracker.setBlockingReadInFlight(false)
        assertEquals(16_384L, tracker.sampleBytesPerSecond())

        // 若无后续块在途，超过默认 2s 停滞阈值即归空
        nowNs += BufferingSpeedTracker.DEFAULT_STALL_TIMEOUT_NS
        assertNull(tracker.sampleBytesPerSecond())

        // 恢复后若第 3 块长期假死超过 2x 上一慢块容限（4s * 2 = 8s），仍会触发真停滞归空
        nowNs += 500_000_000L
        tracker.onTimedBytesRead(bytes = 65_536, elapsedNs = 4_000_000_000L)
        assertEquals(16_384L, tracker.sampleBytesPerSecond())
        tracker.setBlockingReadInFlight(true)
        nowNs += 8_100_000_000L
        assertNull(tracker.sampleBytesPerSecond())
    }

    @Test
    fun fastWholeBlocksSeekAndPauseBehaveConsistently() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        tracker.setBuffering(true)

        // 正常快速整块读取：每 50ms 完成 65_536 B -> ~1.25 MB/s (1_310_720 B/s)
        repeat(10) { step ->
            nowNs = (step + 1) * 50_000_000L
            tracker.onTimedBytesRead(bytes = 65_536, elapsedNs = 50_000_000L)
        }
        val fastRate = tracker.sampleBytesPerSecond()!!
        assertTrue("expected ~1.31 MB/s but was $fastRate", fastRate in 1_250_000L..1_400_000L)

        // 验证切到慢块后执行 seek 与暂停均能立刻清除在途状态与已确认速率
        nowNs += 4_000_000_000L
        tracker.onTimedBytesRead(bytes = 65_536, elapsedNs = 4_000_000_000L)
        assertEquals(16_384L, tracker.sampleBytesPerSecond())

        tracker.setBlockingReadInFlight(true)
        tracker.resetForSeek()
        assertNull(tracker.sampleBytesPerSecond())

        nowNs += 4_000_000_000L
        tracker.onTimedBytesRead(bytes = 65_536, elapsedNs = 4_000_000_000L)
        tracker.setBlockingReadInFlight(true)
        assertEquals(16_384L, tracker.sampleBytesPerSecond())

        tracker.setBuffering(false)
        assertNull(tracker.sampleBytesPerSecond())
    }
}
