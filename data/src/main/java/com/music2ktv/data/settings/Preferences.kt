package com.music2ktv.data.settings

import android.content.Context
import android.content.SharedPreferences
import com.music2ktv.engine.io.DiskCachePolicy
import com.music2ktv.engine.io.PlaybackControlDefaults
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.ktv.LyricLayoutMetrics
import com.music2ktv.engine.update.MirrorMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

val ONLINE_PROVIDERS = listOf("netease", "qq", "lrclib")

data class SettingsState(
    val providerOrder: List<String> = ONLINE_PROVIDERS,
    val enabledProviders: Set<String> = ONLINE_PROVIDERS.toSet(),
    val animations: Boolean = true,
    val lightTheme: Boolean = false,
    val lanAutoStart: Boolean = false,
    val lyricFontSizeSp: Int = LyricLayoutMetrics.DEFAULT_FONT_SIZE_SP,
    val lyricFont: LyricFont = LyricFont.SANS,
    val showTranslation: Boolean = true,
    val vocalCut: Boolean = false,
    /** AI 分离伴奏的混合强度：轻度 75%、标准 100%。 */
    val vocalCutStrength: Float = 1f,
    /** 播放磁盘缓存总大小上限（字节），默认 500MB。 */
    val playbackCacheMaxBytes: Long = DiskCachePolicy.DEFAULT_MAX_BYTES,
    /** 启动时自动静默检查更新（12h 节流，演唱页不打扰）。 */
    val autoCheckUpdate: Boolean = true,
    /** 更新加速线路模式：自动加速 / 仅直连 / 自定义 HTTPS 镜像。 */
    val updateMirrorMode: MirrorMode = MirrorMode.AUTO,
    /** 用户自定义的 HTTPS 镜像前缀（如 `https://mirror.example.com/`）。 */
    val updateCustomMirror: String = "",
    /** 用户点击「忽略此版本」记录的 Release tagName。 */
    val ignoredUpdateTag: String = "",
    /** 最近一次成功完成更新检查的时间戳（毫秒）。 */
    val lastUpdateCheckAtMs: Long = 0L,
)

/** 轻量设置；歌词偏移属于领域数据，另存 Room。返听开关不持久化。 */
class Preferences(
    context: Context,
) : SettingsStore {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(read())
    override val state = _state.asStateFlow()

    override fun animations(enabled: Boolean) = update { putBoolean(KEY_ANIMATIONS, enabled) }

    override fun lightTheme(enabled: Boolean) = update { putBoolean(KEY_LIGHT_THEME, enabled) }

    override fun lanAutoStart(enabled: Boolean) = update { putBoolean(KEY_LAN_AUTO_START, enabled) }

    override fun lyricFontSize(sizeSp: Int) = update { putInt(KEY_LYRIC_FONT_SIZE, LyricLayoutMetrics.clampFontSizeSp(sizeSp)) }

    override fun lyricFont(font: LyricFont) = update { putString(KEY_LYRIC_FONT, font.name) }

    override fun showTranslation(enabled: Boolean) = update { putBoolean(KEY_SHOW_TRANSLATION, enabled) }

    override fun vocalCut(enabled: Boolean) = update { putBoolean(KEY_VOCAL_CUT, enabled) }

    override fun vocalCutStrength(strength: Float) {
        require(
            strength == PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH ||
                strength == PlaybackControlDefaults.VOCAL_CUT_FULL_STRENGTH,
        ) { "消人声强度无效" }
        update { putFloat(KEY_VOCAL_CUT_STRENGTH, strength) }
    }

    override fun playbackCacheMaxBytes(bytes: Long) =
        update { putLong(KEY_PLAYBACK_CACHE_MAX_BYTES, DiskCachePolicy.normalizeMaxBytes(bytes)) }

    override fun autoCheckUpdate(enabled: Boolean) = update { putBoolean(KEY_AUTO_CHECK_UPDATE, enabled) }

    override fun updateMirrorMode(mode: MirrorMode) = update { putString(KEY_UPDATE_MIRROR_MODE, mode.name) }

    override fun updateCustomMirror(prefix: String) = update { putString(KEY_UPDATE_CUSTOM_MIRROR, prefix.trim()) }

    override fun ignoredUpdateTag(tag: String) = update { putString(KEY_IGNORED_UPDATE_TAG, tag.trim()) }

    override fun lastUpdateCheckAt(timestampMs: Long) = update { putLong(KEY_LAST_UPDATE_CHECK_AT, timestampMs.coerceAtLeast(0L)) }

    override fun providerEnabled(
        id: String,
        enabled: Boolean,
    ) {
        require(id in ONLINE_PROVIDERS)
        val set = _state.value.enabledProviders.toMutableSet()
        if (enabled) set += id else set -= id
        update { putStringSet(KEY_PROVIDERS, set) }
    }

    override fun providerFirst(id: String): Boolean {
        val updated = reorderProviderFirst(_state.value.providerOrder, id) ?: return false
        update { putString(KEY_ORDER, updated.joinToString(",")) }
        return true
    }

    companion object {
        internal const val KEY_ORDER = "order"
        internal const val KEY_PROVIDERS = "providers"
        internal const val KEY_ANIMATIONS = "animations"
        internal const val KEY_LIGHT_THEME = "light_theme"
        internal const val KEY_LAN_AUTO_START = "lan_auto_start"
        internal const val KEY_LYRIC_FONT_SIZE = "lyric_font_size"
        internal const val KEY_LYRIC_FONT = "lyric_font"
        internal const val KEY_SHOW_TRANSLATION = "show_translation"
        internal const val KEY_VOCAL_CUT = "vocal_cut"
        internal const val KEY_VOCAL_CUT_STRENGTH = "vocal_cut_strength"
        internal const val KEY_PLAYBACK_CACHE_MAX_BYTES = "playback_cache_max_bytes"
        internal const val KEY_AUTO_CHECK_UPDATE = "auto_check_update"
        internal const val KEY_UPDATE_MIRROR_MODE = "update_mirror_mode"
        internal const val KEY_UPDATE_CUSTOM_MIRROR = "update_custom_mirror"
        internal const val KEY_IGNORED_UPDATE_TAG = "ignored_update_tag"
        internal const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at"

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
            autoCheckUpdate: Boolean = true,
            updateMirrorModeRaw: String? = MirrorMode.AUTO.name,
            updateCustomMirror: String? = "",
            ignoredUpdateTag: String? = "",
            lastUpdateCheckAtMs: Long = 0L,
            vocalCut: Boolean = false,
            vocalCutStrength: Float = 1f,
            lightTheme: Boolean = false,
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
                lightTheme = lightTheme,
                lanAutoStart = lanAutoStart,
                lyricFontSizeSp = LyricLayoutMetrics.clampFontSizeSp(lyricFontSizeSp),
                lyricFont = parseLyricFont(lyricFontRaw),
                showTranslation = showTranslation,
                vocalCut = vocalCut,
                vocalCutStrength =
                    if (vocalCutStrength ==
                        PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH
                    ) {
                        PlaybackControlDefaults.VOCAL_CUT_ATTENUATED_STRENGTH
                    } else {
                        PlaybackControlDefaults.VOCAL_CUT_FULL_STRENGTH
                    },
                playbackCacheMaxBytes = DiskCachePolicy.normalizeMaxBytes(playbackCacheMaxBytes),
                autoCheckUpdate = autoCheckUpdate,
                updateMirrorMode = MirrorMode.parse(updateMirrorModeRaw),
                updateCustomMirror = updateCustomMirror.orEmpty().trim(),
                ignoredUpdateTag = ignoredUpdateTag.orEmpty().trim(),
                lastUpdateCheckAtMs = lastUpdateCheckAtMs.coerceAtLeast(0L),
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
            lightTheme = prefs.getBoolean(KEY_LIGHT_THEME, false),
            lanAutoStart = prefs.getBoolean(KEY_LAN_AUTO_START, false),
            lyricFontSizeSp = prefs.getInt(KEY_LYRIC_FONT_SIZE, LyricLayoutMetrics.DEFAULT_FONT_SIZE_SP),
            lyricFontRaw = prefs.getString(KEY_LYRIC_FONT, LyricFont.SANS.name),
            showTranslation = prefs.getBoolean(KEY_SHOW_TRANSLATION, true),
            playbackCacheMaxBytes = prefs.getLong(KEY_PLAYBACK_CACHE_MAX_BYTES, DiskCachePolicy.DEFAULT_MAX_BYTES),
            autoCheckUpdate = prefs.getBoolean(KEY_AUTO_CHECK_UPDATE, true),
            updateMirrorModeRaw = prefs.getString(KEY_UPDATE_MIRROR_MODE, MirrorMode.AUTO.name),
            updateCustomMirror = prefs.getString(KEY_UPDATE_CUSTOM_MIRROR, ""),
            ignoredUpdateTag = prefs.getString(KEY_IGNORED_UPDATE_TAG, ""),
            lastUpdateCheckAtMs = prefs.getLong(KEY_LAST_UPDATE_CHECK_AT, 0L),
            vocalCut = prefs.getBoolean(KEY_VOCAL_CUT, false),
            vocalCutStrength = prefs.getFloat(KEY_VOCAL_CUT_STRENGTH, 1f),
        )
}
