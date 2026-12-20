package com.music2ktv.ui.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester

internal class TvPickerFocus {
    val home = FocusRequester()
    val queue = FocusRequester()
    val search = FocusRequester()
    val list = FocusRequester()
    val preview = FocusRequester()
    val phone = FocusRequester()
    val player = FocusRequester()
    var songId by mutableStateOf<Long?>(null)
    var groupIndex by mutableIntStateOf(0)
    var searchOpen by mutableStateOf(false)
    var pendingResultFocus = false
}
