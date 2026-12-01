package com.music2ktv.data.source

import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.FileNotFoundException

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

    private fun api(status: NtStatus) = SMBApiException(status.value, SMB2MessageCommandCode.SMB2_CREATE, null)
}
