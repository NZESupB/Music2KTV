package com.music2ktv.data.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PreferencesOrderTest {
    @Test
    fun reorderProviderFirstReturnsNullWhenAlreadyFirst() {
        val current = listOf("netease", "qq", "lrclib")
        assertNull(Preferences.reorderProviderFirst(current, "netease"))
        assertEquals(listOf("qq", "netease", "lrclib"), Preferences.reorderProviderFirst(current, "qq"))
        assertEquals(listOf("lrclib", "netease", "qq"), Preferences.reorderProviderFirst(current, "lrclib"))
    }
}
