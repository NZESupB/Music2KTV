package com.music2ktv.ui.ktv

import com.music2ktv.data.db.QueueRow
import com.music2ktv.data.lan.LanState
import com.music2ktv.data.lyrics.LyricState
import com.music2ktv.data.playback.PlaybackState
import com.music2ktv.data.settings.SettingsState

data class KtvTrackUiState(
    val songId: Long,
    val title: String,
    val artist: String?,
)

data class KtvUiState(
    val playback: PlaybackState = PlaybackState(),
    val track: KtvTrackUiState? = null,
    val lyric: LyricState = LyricState(),
    val settings: SettingsState = SettingsState(),
    val queue: List<QueueRow> = emptyList(),
    val lan: LanState = LanState(),
    val levels: List<Float> = List(32) { 0f },
) {
    val nextSong: QueueRow? get() = playback.nextSong(queue)
}

data class KtvActions(
    val togglePause: () -> Unit = {},
    val seekBy: (Long) -> Unit = {},
    val seekTo: (Long) -> Unit = {},
    val setVocalCut: (Boolean) -> Unit = {},
    val setVocalCutStrength: (Float) -> Unit = {},
    val restart: () -> Unit = {},
    val next: (Long?) -> Unit = {},
    val setShowTranslation: (Boolean) -> Unit = {},
    val setLyricFontSize: (Int) -> Unit = {},
    val cycleLyricFont: () -> Unit = {},
    val nextLyricCandidate: () -> Unit = {},
    val offsetLyricsBy: (Long) -> Unit = {},
    val refreshLyrics: () -> Unit = {},
)
