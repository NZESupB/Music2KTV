package com.music2ktv.engine.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppVersionTest {
    @Test
    fun `parses standard and prerelease versions with or without v prefix`() {
        assertEquals(AppVersion(0, 3, 0), AppVersion.parse("v0.3.0"))
        assertEquals(AppVersion(0, 3, 0), AppVersion.parse("0.3.0"))
        assertEquals(AppVersion(0, 3, 0), AppVersion.parse("V0.3"))
        assertEquals(AppVersion(0, 3, 0, "rc2"), AppVersion.parse("v0.3.0-rc2"))
        assertEquals(AppVersion(1, 2, 3, "beta.1", "6"), AppVersion.parse("v1.2.3-beta.1+6"))
    }

    @Test
    fun `rejects invalid version strings`() {
        assertNull(AppVersion.parse(""))
        assertNull(AppVersion.parse("latest"))
        assertNull(AppVersion.parse("v-1.0.0"))
        assertNull(AppVersion.parse("v0.3.0-"))
        assertNull(AppVersion.parse("v1"))
        assertNull(AppVersion.parse("v1.2.3.4"))
    }

    @Test
    fun `orders stable above prerelease and rc10 above rc2 numerically`() {
        val stable = AppVersion.parse("v0.3.0")!!
        val rc10 = AppVersion.parse("v0.3.0-rc10")!!
        val rc2 = AppVersion.parse("v0.3.0-rc2")!!
        val rc1 = AppVersion.parse("v0.3.0-rc1")!!
        val beta1 = AppVersion.parse("v0.3.0-beta.1")!!

        assertTrue(stable > rc10)
        assertTrue(rc10 > rc2)
        assertTrue(rc2 > rc1)
        assertTrue(rc1 > beta1)
        assertEquals(0, AppVersion.parse("v0.3.0")!!.compareTo(AppVersion.parse("0.3.0")!!))
    }

    @Test
    fun `supports same version with higher hinted versionCode`() {
        val v030 = AppVersion.parse("0.3.0")!!
        assertFalse(v030.isNewerThan(v030))
        assertFalse(v030.isNewerThan(v030, remoteVersionCode = 6L, currentVersionCode = 6L))
        assertTrue(v030.isNewerThan(v030, remoteVersionCode = 7L, currentVersionCode = 6L))
    }
}
