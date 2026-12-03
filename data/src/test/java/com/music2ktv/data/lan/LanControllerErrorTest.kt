package com.music2ktv.data.lan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanControllerErrorTest {
    @Test
    fun sanitizeLanErrorRedactsSecretsPathsAndNewlines() {
        val raw =
            "Permission\nDenial for http://admin:secret@192.168.1.2:8765/#token=abcdef012345 " +
                "with Bearer xyz999 at /data/user/0/com.music2ktv/files/a.json"
        val sanitized = LanController.sanitizeLanError("SecurityException", raw)
        assertTrue(sanitized.startsWith("SecurityException: "))
        assertFalse(sanitized.contains('\n'))
        assertFalse(sanitized.contains("secret"))
        assertFalse(sanitized.contains("abcdef012345"))
        assertFalse(sanitized.contains("xyz999"))
        assertFalse(sanitized.contains("/data/user/0"))
        assertTrue(sanitized.contains("token=***"))
        assertTrue(sanitized.contains("Bearer ***"))
    }

    @Test
    fun sanitizeLanErrorHandlesBlankMessageAndTruncation() {
        assertEquals("IllegalStateException", LanController.sanitizeLanError("IllegalStateException", null))
        assertEquals("IllegalStateException", LanController.sanitizeLanError("IllegalStateException", "   "))

        val longMsg = "x".repeat(150)
        val formatted = LanController.formatLanError("服务启动失败", IllegalStateException(longMsg))
        assertTrue(formatted.startsWith("服务启动失败（IllegalStateException: "))
        assertTrue(formatted.endsWith("…）"))
    }
}
