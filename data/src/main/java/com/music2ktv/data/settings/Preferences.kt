package com.music2ktv.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

val ONLINE_PROVIDERS = listOf("netease", "qq", "lrclib")

data class SettingsState(
    val providerOrder: List<String> = ONLINE_PROVIDERS,
    val enabledProviders: Set<String> = ONLINE_PROVIDERS.toSet(),
    val animations: Boolean = true,
    val lanAutoStart: Boolean = false,
    val lyricFontSizeSp: Int = LyricLayoutMetrics.DEFAULT_FONT_SIZE_SP,
    val lyricFont: LyricFont = LyricFont.SANS,
    val showTranslation: Boolean = true,
    /** 播放磁盘缓存总大小上限（字节），默认 500MB。 */
    val playbackCacheMaxBytes: Long = DiskCachePolicy.DEFAULT_MAX_BYTES,
)

/** 轻量设置；歌词偏移属于领域数据，另存 Room。返听开关不持久化。 */
class Preferences(
    context: Context,
) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    val state = _state.asStateFlow()

    fun animations(enabled: Boolean) = update { putBoolean(KEY_ANIMATIONS, enabled) }

    fun lanAutoStart(enabled: Boolean) = update { putBoolean(KEY_LAN_AUTO_START, enabled) }

    fun lyricFontSize(sizeSp: Int) = update { putInt(KEY_LYRIC_FONT_SIZE, LyricLayoutMetrics.clampFontSizeSp(sizeSp)) }

    fun lyricFont(font: LyricFont) = update { putString(KEY_LYRIC_FONT, font.name) }

    fun showTranslation(enabled: Boolean) = update { putBoolean(KEY_SHOW_TRANSLATION, enabled) }

    fun playbackCacheMaxBytes(bytes: Long) = update { putLong(KEY_PLAYBACK_CACHE_MAX_BYTES, DiskCachePolicy.normalizeMaxBytes(bytes)) }

    fun providerEnabled(
        id: String,
        enabled: Boolean,
    ) {
        require(id in ONLINE_PROVIDERS)
        val set = _state.value.enabledProviders.toMutableSet()
        if (enabled) set += id else set -= id
        update { putStringSet(KEY_PROVIDERS, set) }
    }

    fun providerFirst(id: String): Boolean {
        val updated = reorderProviderFirst(_state.value.providerOrder, id) ?: return false
        update { putString(KEY_ORDER, updated.joinToString(",")) }
        return true
    }

    companion object {
        internal const val KEY_ORDER = "order"
        internal const val KEY_PROVIDERS = "providers"
        internal const val KEY_ANIMATIONS = "animations"
        internal const val KEY_LAN_AUTO_START = "lan_auto_start"
        internal const val KEY_LYRIC_FONT_SIZE = "lyric_font_size"
        internal const val KEY_LYRIC_FONT = "lyric_font"
        internal const val KEY_SHOW_TRANSLATION = "show_translation"
        internal const val KEY_PLAYBACK_CACHE_MAX_BYTES = "playback_cache_max_bytes"

        internal fun reorderProviderFirst(
            order: List<String>,
            id: String,
        ): List<String>? {
            require(id in ONLINE_PROVIDERS)
            if (order.firstOrNull() == id) return null
            return listOf(id) + order.filter { it != id }
        }

        internal fun parseLyricFont(raw: String?): LyricFont = LyricFont.entries.firstOrNull { it.name == raw } ?: LyricFont.SANS

        internal fun parseState(
            orderRaw: String?,
            providersRaw: Set<String>?,
            animations: Boolean,
            lanAutoStart: Boolean,
            lyricFontSizeSp: Int,
            lyricFontRaw: String?,
            showTranslation: Boolean,
            playbackCacheMaxBytes: Long = DiskCachePolicy.DEFAULT_MAX_BYTES,
        ): SettingsState {
            val order =
                orderRaw
                    .orEmpty()
                    .split(',')
                    .filter { it in ONLINE_PROVIDERS }
                    .distinct()
            return SettingsState(
                providerOrder = order + ONLINE_PROVIDERS.filter { it !in order },
                enabledProviders = (providersRaw ?: ONLINE_PROVIDERS.toSet()).intersect(ONLINE_PROVIDERS.toSet()),
                animations = animations,
                lanAutoStart = lanAutoStart,
                lyricFontSizeSp = LyricLayoutMetrics.clampFontSizeSp(lyricFontSizeSp),
                lyricFont = parseLyricFont(lyricFontRaw),
                showTranslation = showTranslation,
                playbackCacheMaxBytes = DiskCachePolicy.normalizeMaxBytes(playbackCacheMaxBytes),
            )
        }
    }

    private fun update(block: SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(block).apply()
        _state.value = read()
    }

    private fun read(): SettingsState =
        parseState(
            orderRaw = prefs.getString(KEY_ORDER, ""),
            providersRaw = prefs.getStringSet(KEY_PROVIDERS, ONLINE_PROVIDERS.toSet()),
            animations = prefs.getBoolean(KEY_ANIMATIONS, true),
            lanAutoStart = prefs.getBoolean(KEY_LAN_AUTO_START, false),
            lyricFontSizeSp = prefs.getInt(KEY_LYRIC_FONT_SIZE, LyricLayoutMetrics.DEFAULT_FONT_SIZE_SP),
            lyricFontRaw = prefs.getString(KEY_LYRIC_FONT, LyricFont.SANS.name),
            showTranslation = prefs.getBoolean(KEY_SHOW_TRANSLATION, true),
            playbackCacheMaxBytes = prefs.getLong(KEY_PLAYBACK_CACHE_MAX_BYTES, DiskCachePolicy.DEFAULT_MAX_BYTES),
        )
}
