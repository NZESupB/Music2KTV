package com.music2ktv.ui.microphone

import com.music2ktv.data.audio.MicrophoneState

data class MicrophoneUiState(
    val microphone: MicrophoneState = MicrophoneState(),
)

data class MicrophoneActions(
    val start: () -> Unit = {},
    val stop: () -> Unit = {},
    val select: (Int?) -> Unit = {},
    val gain: (Float) -> Unit = {},
    val reverb: (Boolean) -> Unit = {},
)
