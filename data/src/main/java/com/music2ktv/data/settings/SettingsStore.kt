package com.music2ktv.data.settings

import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.update.MirrorMode
import kotlinx.coroutines.flow.StateFlow

interface SettingsStore {
    val state: StateFlow<SettingsState>

    fun animations(enabled: Boolean)

    fun lightTheme(enabled: Boolean)

    fun lanAutoStart(enabled: Boolean)

    fun lyricFontSize(sizeSp: Int)

    fun lyricFont(font: LyricFont)

    fun showTranslation(enabled: Boolean)

    fun vocalCut(enabled: Boolean)

    fun vocalCutStrength(strength: Float)

    fun playbackCacheMaxBytes(bytes: Long)

    fun autoCheckUpdate(enabled: Boolean)

    fun updateMirrorMode(mode: MirrorMode)

    fun updateCustomMirror(prefix: String)

    fun ignoredUpdateTag(tag: String)

    fun lastUpdateCheckAt(timestampMs: Long)

    fun providerEnabled(
        id: String,
        enabled: Boolean,
    )

    fun providerFirst(id: String): Boolean
}
