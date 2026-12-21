package com.music2ktv.ui.settings

import com.music2ktv.data.lan.LanState
import com.music2ktv.data.settings.SettingsState
import com.music2ktv.data.update.UpdateState
import com.music2ktv.engine.ktv.LyricFont
import com.music2ktv.engine.update.MirrorMode

data class SettingsUiState(
    val settings: SettingsState = SettingsState(),
    val lan: LanState = LanState(),
    val cacheUsage: Long = 0L,
    val update: UpdateState = UpdateState.Idle,
    val currentVersionName: String = "",
    val currentVersionCode: Long = 0L,
    val supportedAbis: List<String> = emptyList(),
)

data class SettingsActions(
    val setAnimations: (Boolean) -> Unit = {},
    val setLightTheme: (Boolean) -> Unit = {},
    val setLanAutoStart: (Boolean) -> Unit = {},
    val setLyricFontSize: (Int) -> Unit = {},
    val setLyricFont: (LyricFont) -> Unit = {},
    val setShowTranslation: (Boolean) -> Unit = {},
    val clearPlaybackCache: () -> Unit = {},
    val setCacheMaxBytes: (Long) -> Unit = {},
    val setProviderEnabled: (String, Boolean) -> Unit = { _, _ -> },
    val setProviderFirst: (String) -> Unit = {},
    val openUpdateDialog: () -> Unit = {},
    val installReadyApk: () -> Unit = {},
    val checkForUpdates: (Boolean) -> Unit = {},
    val setAutoCheckUpdate: (Boolean) -> Unit = {},
    val setUpdateMirrorMode: (MirrorMode) -> Unit = {},
    val saveCustomUpdateMirror: (String) -> String? = { null },
    val refreshCacheUsage: () -> Unit = {},
)
