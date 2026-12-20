package com.music2ktv.ui.ktv

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import com.music2ktv.engine.io.PlaybackControlDefaults
import android.view.KeyEvent as AndroidKeyEvent

internal enum class PlaybackOverlay { NONE, CONTROLS, QUICK, HOME }

@Composable
internal fun rememberKtvKeyHandler(
    active: Boolean,
    skip: Boolean,
    overlay: PlaybackOverlay,
    hasCurrentTrack: Boolean,
    plainPagingActive: Boolean,
    onOverlay: (PlaybackOverlay) -> Unit,
    onSkip: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onPage: (Int) -> Unit,
): Modifier {
    var longPress by remember { mutableStateOf(false) }
    return Modifier.onPreviewKeyEvent { event ->
        if (!active || skip || overlay == PlaybackOverlay.HOME) return@onPreviewKeyEvent false
        val code = event.nativeKeyEvent.keyCode
        val down = event.type == KeyEventType.KeyDown
        when {
            code == AndroidKeyEvent.KEYCODE_MENU -> {
                if (!down) onOverlay(if (overlay == PlaybackOverlay.QUICK) PlaybackOverlay.NONE else PlaybackOverlay.QUICK)
                true
            }
            code == AndroidKeyEvent.KEYCODE_CHANNEL_UP || code == AndroidKeyEvent.KEYCODE_MEDIA_NEXT -> {
                if (!down && hasCurrentTrack) onSkip()
                true
            }
            code == AndroidKeyEvent.KEYCODE_DPAD_CENTER || code == AndroidKeyEvent.KEYCODE_ENTER -> {
                if (down && event.nativeKeyEvent.repeatCount > 0) {
                    longPress = true
                    onOverlay(PlaybackOverlay.QUICK)
                    true
                } else if (!down && longPress) {
                    longPress = false
                    true
                } else if (overlay == PlaybackOverlay.NONE) {
                    if (!down) onOverlay(PlaybackOverlay.CONTROLS)
                    true
                } else {
                    false
                }
            }
            overlay == PlaybackOverlay.NONE &&
                code in listOf(AndroidKeyEvent.KEYCODE_DPAD_LEFT, AndroidKeyEvent.KEYCODE_DPAD_RIGHT) -> {
                if (down) {
                    onSeekBy(
                        if (code == AndroidKeyEvent.KEYCODE_DPAD_LEFT) {
                            -PlaybackControlDefaults.SEEK_STEP_MS
                        } else {
                            PlaybackControlDefaults.SEEK_STEP_MS
                        },
                    )
                }
                true
            }
            overlay == PlaybackOverlay.NONE &&
                plainPagingActive &&
                code in listOf(AndroidKeyEvent.KEYCODE_DPAD_UP, AndroidKeyEvent.KEYCODE_DPAD_DOWN) -> {
                if (down) onPage(if (code == AndroidKeyEvent.KEYCODE_DPAD_UP) -1 else 1)
                true
            }
            else -> false
        }
    }
}
