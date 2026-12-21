package com.music2ktv.ui.ktv

import com.music2ktv.AppContainer
import com.music2ktv.ui.settings.SettingsActions

internal class KtvStateHolder(
    private val app: AppContainer,
    settingsActions: SettingsActions,
) {
    val playback = app.playback.state
    val lyrics = app.lyrics.state
    val levels = app.playback.levels
    val actions =
        KtvActions(
            togglePause = app.playback::togglePause,
            seekBy = app.playback::seekBy,
            seekTo = app.playback::seekTo,
            setVocalCut = app.playback::setVocalCut,
            setVocalCutStrength = app.playback::setVocalCutStrength,
            restart = app.playback::restart,
            next = { current -> if (playback.value.queueId == current) app.playback.next() },
            setShowTranslation = settingsActions.setShowTranslation,
            setLyricFontSize = settingsActions.setLyricFontSize,
            cycleLyricFont = {
                val entries = com.music2ktv.engine.ktv.LyricFont.entries
                val next = entries[(entries.indexOf(app.preferences.state.value.lyricFont) + 1) % entries.size]
                settingsActions.setLyricFont(next)
            },
            nextLyricCandidate = app.lyrics::nextCandidate,
            offsetLyricsBy = app.lyrics::offsetBy,
            refreshLyrics = app.lyrics::refresh,
        )

    fun start() = app.playback.start()

    suspend fun loadArtwork(songId: Long): ByteArray? = app.artwork.read(app.library.song(songId))
}
