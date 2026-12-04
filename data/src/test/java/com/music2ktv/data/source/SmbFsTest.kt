package com.music2ktv.data.source

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.music2ktv.engine.io.BufferingSpeedTracker
import com.music2ktv.engine.io.RemoteReadObserver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException
import java.io.IOException

class SmbFsTest {
    @Test
    fun smbPathJoinsBaseAndConvertsSeparators() {
        assertEquals("", smbPath("", ""))
        assertEquals("音乐", smbPath("音乐", ""))
        assertEquals("a\\b", smbPath("", "a/b"))
        assertEquals("音乐\\华语\\周杰伦\\晴天.mp3", smbPath("/音乐/华语/", "周杰伦/晴天.mp3"))
        assertEquals("音乐\\歌 手", smbPath("音乐\\", "/歌 手/"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun smbPathRejectsParentSegments() {
        smbPath("音乐", "../secret")
    }

    @Test
    fun connectionErrorsTriggerReconnect() {
        assertTrue(isConnectionError(TransportException("closed")))
        assertTrue(isConnectionError(SMBRuntimeException("wrapped")))
        assertTrue(isConnectionError(api(NtStatus.STATUS_NETWORK_NAME_DELETED)))
        assertFalse(isConnectionError(api(NtStatus.STATUS_OBJECT_NAME_NOT_FOUND)))
        assertFalse(isConnectionError(IllegalStateException()))
    }

    @Test
    fun errorMessagesAreChinese() {
        assertEquals("SMB 认证失败，请检查用户名和密码", authMessage(NtStatus.STATUS_LOGON_FAILURE))
        assertEquals("SMB 共享不存在：music", shareMessage(NtStatus.STATUS_BAD_NETWORK_NAME, "music"))
        val notFound = smbApiError(api(NtStatus.STATUS_OBJECT_PATH_NOT_FOUND), "a/b")
        assertTrue(notFound is FileNotFoundException)
        assertEquals("SMB 路径不存在：a/b", notFound.message)
    }

    @Test
    fun slowWholeBlockReadMeasuresElapsedTimeAndReportsTrueRate() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        tracker.setBuffering(true)
        var inFlightObservedInsideRead = false
        val trackerObserver =
            object : RemoteReadObserver {
                override fun onBytesRead(bytes: Int) = tracker.onBytesRead(bytes)

                override fun setBlockingReadInFlight(inFlight: Boolean) {
                    tracker.setBlockingReadInFlight(inFlight)
                }

                override fun onTimedBytesRead(
                    bytes: Int,
                    elapsedNs: Long,
                ) = tracker.onTimedBytesRead(bytes, elapsedNs)
            }

        var readCall = 0
        val smb =
            SmbFs(
                config = SourceConfig.Smb("192.168.1.10", 445, "music", "", null, null, null),
                readObserver = trackerObserver,
                clockNs = { nowNs },
                readBlockOverride = { _, _, position, buffer, offset, length ->
                    readCall += 1
                    if (readCall == 1) {
                        // 首块尚未读完前：时间推进到 2.5s 时仍必须返回 null
                        nowNs += 2_500_000_000L
                        assertNull(tracker.sampleBytesPerSecond())
                        nowNs += 1_500_000_000L
                    } else {
                        // 第 2 块阻塞期间（已过 2.5s）：仍稳态维持第 1 块的 16 KB/s，不会跌为 null
                        nowNs += 2_500_000_000L
                        inFlightObservedInsideRead = tracker.sampleBytesPerSecond() == 16_384L
                        nowNs += 1_500_000_000L
                    }
                    for (i in 0 until length) {
                        buffer[offset + i] = ((position + i) and 0xFF).toByte()
                    }
                    length
                },
            )

        smb.openRandomAccess("/song.mp3", 256L * 1024L).let { source ->
            val buf = ByteArray(64 * 1024)
            assertEquals(64 * 1024, source.read(0L, buf, 0, buf.size))
            assertEquals(16_384L, tracker.sampleBytesPerSecond())

            assertEquals(64 * 1024, source.read(64L * 1024L, buf, 0, buf.size))
            assertTrue(inFlightObservedInsideRead)
            assertEquals(16_384L, tracker.sampleBytesPerSecond())
        }
    }

    @Test
    fun fastWholeBlockReadsAndFailedReadCleanup() {
        var nowNs = 0L
        val tracker = BufferingSpeedTracker(clockNs = { nowNs })
        tracker.setBuffering(true)
        val inFlightStates = mutableListOf<Boolean>()
        val observer =
            object : RemoteReadObserver {
                override fun onBytesRead(bytes: Int) = tracker.onBytesRead(bytes)

                override fun setBlockingReadInFlight(inFlight: Boolean) {
                    inFlightStates += inFlight
                    tracker.setBlockingReadInFlight(inFlight)
                }

                override fun onTimedBytesRead(
                    bytes: Int,
                    elapsedNs: Long,
                ) = tracker.onTimedBytesRead(bytes, elapsedNs)
            }

        var failNext = false
        val smb =
            SmbFs(
                config = SourceConfig.Smb("192.168.1.10", 445, "music", "", null, null, null),
                readObserver = observer,
                clockNs = { nowNs },
                readBlockOverride = { _, _, _, buffer, offset, length ->
                    if (failNext) throw IOException("simulated reset")
                    nowNs += 50_000_000L
                    buffer.fill(1, offset, offset + length)
                    length
                },
            )

        val source = smb.openRandomAccess("/fast.mp3", 1024L * 1024L)
        val buf = ByteArray(64 * 1024)
        repeat(8) { step ->
            assertEquals(64 * 1024, source.read(step * 64L * 1024L, buf, 0, buf.size))
        }
        val fastRate = tracker.sampleBytesPerSecond()!!
        assertTrue("expected fast whole-block SMB ~1.31 MB/s but was $fastRate", fastRate in 1_250_000L..1_400_000L)

        // 阻塞读取抛异常时必须在 finally 中清理在途标志且不误计字节
        failNext = true
        val failed = runCatching { source.read(512L * 1024L, buf, 0, buf.size) }.isFailure
        assertTrue(failed)
        assertFalse(inFlightStates.last())
    }

    private fun api(status: NtStatus) = SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, null)
}
