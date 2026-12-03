package com.music2ktv.data.settings

import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PreferencesOrderTest {
    @Test
    fun reorderProviderFirstReturnsNullWhenAlreadyFirst() {
        val current = listOf("netease", "qq", "lrclib")
        assertNull(Preferences.reorderProviderFirst(current, "netease"))
        assertEquals(listOf("qq", "netease", "lrclib"), Preferences.reorderProviderFirst(current, "qq"))
        assertEquals(listOf("lrclib", "netease", "qq"), Preferences.reorderProviderFirst(current, "lrclib"))
    }

    @Test
    fun parseStatePreservesNonTemplatePrefsAndClampsLyricSettings() {
        val parsed =
            Preferences.parseState(
                orderRaw = "qq,netease",
                providersRaw = setOf("qq", "lrclib", "legacy_unknown"),
                animations = false,
                lanAutoStart = true,
                lyricFontSizeSp = 120,
                lyricFontRaw = "SERIF",
                showTranslation = false,
            )
        assertEquals(listOf("qq", "netease", "lrclib"), parsed.providerOrder)
        assertEquals(setOf("qq", "lrclib"), parsed.enabledProviders)
        assertFalse(parsed.animations)
        assertTrue(parsed.lanAutoStart)
        assertEquals(LyricLayoutMetrics.MAX_FONT_SIZE_SP, parsed.lyricFontSizeSp)
        assertEquals(LyricFont.SERIF, parsed.lyricFont)
        assertFalse(parsed.showTranslation)

        val fallback =
            Preferences.parseState(
                orderRaw = "",
                providersRaw = null,
                animations = true,
                lanAutoStart = false,
                lyricFontSizeSp = 8,
                lyricFontRaw = "UNKNOWN_FONT",
                showTranslation = true,
            )
        assertEquals(LyricLayoutMetrics.MIN_FONT_SIZE_SP, fallback.lyricFontSizeSp)
        assertEquals(LyricFont.SANS, fallback.lyricFont)
        assertTrue(fallback.showTranslation)
    }
}
