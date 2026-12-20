package com.music2ktv.ui.shell

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.R
import com.music2ktv.ui.AppScreen
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.ToastMessage
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassModalOverlay
import com.music2ktv.ui.components.ToastHost
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.theme.UiTokens

@Composable
internal fun TvHeader(
    current: AppScreen,
    queueSize: Int,
    hasUpdate: Boolean,
    focus: TvPickerFocus,
    toast: ToastMessage?,
    navigate: (AppScreen) -> Unit,
) {
    val isTouch = LocalIsTouch.current
    var more by remember { mutableStateOf(false) }
    val picker = current == AppScreen.PICKER
    Row(
        Modifier.fillMaxWidth().height(UiTokens.pageHeaderMinHeight(isTouch)),
        horizontalArrangement = Arrangement.spacedBy(UiTokens.SpacingTight),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Image(painterResource(R.mipmap.ic_launcher_foreground), null, Modifier.size(36.dp))
        Text("Music2KTV", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            if (!picker || !focus.searchOpen) ToastHost(toast)
        }
        CapsuleButton(
            "点歌",
            { navigate(AppScreen.PICKER) },
            Modifier.focusRequester(focus.home).focusProperties { if (picker) down = focus.list },
            selected = picker,
        )
        CapsuleButton(
            "已点 $queueSize",
            { navigate(AppScreen.QUEUE) },
            Modifier.focusRequester(focus.queue).focusProperties { if (picker) down = focus.preview },
            selected = current == AppScreen.QUEUE,
        )
        CapsuleButton(if (hasUpdate) "更多  •" else "更多", { more = true }, selected = !picker && current != AppScreen.QUEUE)
    }
    if (more) {
        GlassModalOverlay(true, { more = false }, maxWidth = 340.dp) {
            Text("更多功能", style = MaterialTheme.typography.titleLarge)
            val first = rememberFocusOn(Unit)
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(UiTokens.sectionSpacing(isTouch)),
            ) {
                listOf(AppScreen.PHONE, AppScreen.SOURCES, AppScreen.MICROPHONE, AppScreen.SETTINGS).forEach { item ->
                    CapsuleButton(
                        if (hasUpdate && item == AppScreen.SETTINGS) "设置 · 有新版本" else item.label,
                        {
                            more = false
                            navigate(item)
                        },
                        Modifier.fillMaxWidth().then(if (!isTouch && item == AppScreen.PHONE) Modifier.focusRequester(first) else Modifier),
                        selected = item == current,
                    )
                }
                CapsuleButton("返回", { more = false }, Modifier.fillMaxWidth())
            }
        }
    }
}
