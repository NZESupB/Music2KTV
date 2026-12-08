package com.music2ktv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.ui.components.MiniPlayer
import com.music2ktv.ui.components.ToastHost
import com.music2ktv.ui.glass.BackdropSource
import com.music2ktv.ui.glass.Blob
import com.music2ktv.ui.glass.GlassBackdrop
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.screens.KtvScreen
import com.music2ktv.ui.screens.MicrophoneScreen
import com.music2ktv.ui.screens.PhoneScreen
import com.music2ktv.ui.screens.PickerScreen
import com.music2ktv.ui.screens.QueueScreen
import com.music2ktv.ui.screens.SettingsScreen
import com.music2ktv.ui.screens.SourcesScreen
import com.music2ktv.ui.theme.Palette

enum class AppScreen(
    val label: String,
) {
    PICKER("点歌"),
    QUEUE("已点"),
    SOURCES("数据源"),
    KTV("演唱"),
    PHONE("手机点歌"),
    MICROPHONE("麦克风"),
    SETTINGS("设置"),
}

/** 侧栏可见项：演唱不再作为导航项，改由主页常驻迷你播放器进入全屏演唱。 */
private val NAV_ITEMS =
    listOf(
        AppScreen.PICKER,
        AppScreen.QUEUE,
        AppScreen.SOURCES,
        AppScreen.PHONE,
        AppScreen.MICROPHONE,
        AppScreen.SETTINGS,
    )

/**
 * 应用外壳：左侧玻璃导航栏 + 右侧内容。导航项按 OK 切换页面（不随焦点切换：内容区节点被移除时
 * 系统会把焦点交给侧栏，随焦点切换会导致页面跳回）。每次切换后焦点进入新页面的主要元素。
 * 非点歌页按返回键回到主页（点歌页）；主页不提供显式退出按钮，系统返回键保持原生退出语义。
 * 除全屏演唱外，内容区底部常驻迷你播放器，切页与返回主页都不会停播或清空队列。
 */
@Composable
fun AppShell(vm: MainViewModel = viewModel(factory = MainViewModel.Factory)) {
    var screen by rememberSaveable { mutableStateOf(AppScreen.PICKER) }
    // 每次导航递增，新页面据此把焦点放到自己的主要元素上（初值 1：启动时聚焦点歌）
    var focusToken by rememberSaveable { mutableIntStateOf(1) }
    val navigate: (AppScreen) -> Unit = {
        if (it == AppScreen.KTV && vm.playback.value.song == null) vm.startPlayback()
        screen = it
        focusToken++
    }
    val backToPicker: () -> Unit = { navigate(AppScreen.PICKER) }
    val toast by vm.toast.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()
    BackHandler(enabled = screen != AppScreen.PICKER && screen != AppScreen.KTV) { backToPicker() }

    if (screen == AppScreen.KTV) {
        KtvScreen(vm, onExit = backToPicker, onPhone = { navigate(AppScreen.PHONE) })
        return
    }

    val isTouch = LocalIsTouch.current
    val rootPadding =
        if (isTouch) {
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 12.dp, vertical = 8.dp)
        } else {
            Modifier.padding(horizontal = 48.dp, vertical = 27.dp)
        }

    GlassBackdrop(source = AppBackdrop, modifier = Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize().then(rootPadding)) {
            NavRail(current = screen, queueSize = queue.size, onSelect = navigate)
            Spacer(Modifier.width(if (isTouch) 12.dp else 20.dp))
            Column(Modifier.weight(1f).fillMaxHeight()) {
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (screen) {
                        AppScreen.PICKER -> PickerScreen(vm, focusToken)
                        AppScreen.QUEUE ->
                            QueueScreen(vm, focusToken, onBack = backToPicker, onPickSongs = backToPicker, onPlay = {
                                vm.startPlayback()
                                navigate(AppScreen.KTV)
                            })
                        AppScreen.SOURCES -> SourcesScreen(vm, focusToken, onBack = backToPicker)
                        AppScreen.KTV -> Unit
                        AppScreen.PHONE -> PhoneScreen(vm, focusToken, onBack = backToPicker)
                        AppScreen.MICROPHONE -> MicrophoneScreen(vm, focusToken, onBack = backToPicker)
                        AppScreen.SETTINGS ->
                            SettingsScreen(vm, focusToken, onBack = backToPicker, onMicrophone = { navigate(AppScreen.MICROPHONE) })
                    }
                }
                MiniPlayer(
                    playback = playback,
                    queueSize = queue.size,
                    onTogglePlay = vm.player::togglePause,
                    onOpenKtv = { navigate(AppScreen.KTV) },
                    onOpenQueue = { navigate(AppScreen.QUEUE) },
                    onOpenPicker = { navigate(AppScreen.PICKER) },
                    modifier = Modifier.padding(top = if (isTouch) 6.dp else 10.dp),
                )
            }
        }
        ToastHost(toast, Modifier.align(Alignment.BottomCenter).padding(bottom = 36.dp))
    }
}

@Composable
private fun NavRail(
    current: AppScreen,
    queueSize: Int,
    onSelect: (AppScreen) -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val columnModifier =
        Modifier
            .padding(if (isTouch) 8.dp else 10.dp)
            .let { if (isTouch) it.verticalScroll(rememberScrollState()) else it }
    GlassPanel(Modifier.width(if (isTouch) 116.dp else 132.dp).fillMaxHeight()) {
        Column(columnModifier, verticalArrangement = Arrangement.spacedBy(if (isTouch) 4.dp else 6.dp)) {
            Text("Music2KTV", style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.padding(6.dp))
            Spacer(Modifier.height(4.dp))
            NAV_ITEMS.forEach { item ->
                val label = if (item == AppScreen.QUEUE && queueSize > 0) "${item.label} $queueSize" else item.label
                GlassSurface(
                    onClick = { onSelect(item) },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(if (isTouch) 44.dp else 36.dp)
                            // 侧栏首尾不向上/下越界，避免焦点按几何就近跳进内容区
                            .focusProperties {
                                if (item == NAV_ITEMS.first()) up = FocusRequester.Cancel
                                if (item == NAV_ITEMS.last()) down = FocusRequester.Cancel
                            },
                    style = GlassStyles.Capsule,
                    selected = item == current,
                ) {
                    if (item == current) {
                        Box(
                            Modifier
                                .align(Alignment.CenterStart)
                                .padding(start = 6.dp)
                                .width(3.dp)
                                .height(14.dp)
                                .clip(RoundedCornerShape(percent = 50))
                                .background(Palette.Magenta),
                        )
                    }
                    Text(
                        label,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        modifier = Modifier.align(Alignment.CenterStart).padding(start = if (isTouch) 12.dp else 16.dp),
                    )
                }
            }
        }
    }
}

/** 全局背景：深色渐变 + 品牌色大光晕，供玻璃层模糊。 */
private val AppBackdrop =
    BackdropSource.Gradient(
        colors = listOf(Palette.BgTop, Palette.BgBottom, Color(0xFF12324A)),
        blobs =
            listOf(
                Blob(0.18f, 0.30f, 0.30f, Palette.Magenta.copy(alpha = 0.50f)),
                Blob(0.82f, 0.72f, 0.34f, Palette.Cyan.copy(alpha = 0.36f)),
                Blob(0.56f, 0.12f, 0.22f, Palette.Violet.copy(alpha = 0.50f)),
                Blob(0.10f, 0.88f, 0.16f, Palette.Amber.copy(alpha = 0.40f)),
            ),
    )
