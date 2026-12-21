package com.music2ktv.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.music2ktv.ui.components.GlassModalHost
import com.music2ktv.ui.glass.GlassBackdrop
import com.music2ktv.ui.ktv.CoverRequest
import com.music2ktv.ui.ktv.KtvTrackUiState
import com.music2ktv.ui.ktv.KtvUiState
import com.music2ktv.ui.ktv.rememberArtwork
import com.music2ktv.ui.microphone.MicrophoneUiState
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.motion.collectWhileActive
import com.music2ktv.ui.motion.rememberSystemMotionAllowed
import com.music2ktv.ui.phone.PhoneUiState
import com.music2ktv.ui.queue.QueueUiState
import com.music2ktv.ui.screens.KtvScreen
import com.music2ktv.ui.screens.MicrophoneScreen
import com.music2ktv.ui.screens.PhoneScreen
import com.music2ktv.ui.screens.QueueScreen
import com.music2ktv.ui.screens.SettingsScreen
import com.music2ktv.ui.screens.SourcesScreen
import com.music2ktv.ui.screens.TvPickerScreen
import com.music2ktv.ui.shell.AppBackdrop
import com.music2ktv.ui.shell.LightBackdrop
import com.music2ktv.ui.shell.MiniPlayer
import com.music2ktv.ui.shell.TvHeader
import com.music2ktv.ui.shell.TvPickerFocus
import com.music2ktv.ui.theme.Music2KtvTheme
import com.music2ktv.ui.theme.UiTokens
import com.music2ktv.ui.update.UpdateDialog
import kotlinx.coroutines.delay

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

/**
 * 应用外壳：顶部统一导航栏 + 主内容区 + 底部常驻迷你播放器。
 * 非点歌页按返回键回到主页（点歌页）；主页不提供显式退出按钮，系统返回键保持原生退出语义。
 * 除全屏演唱外，内容区底部常驻迷你播放器，切页与返回主页都不会停播或清空队列。
 */
@Composable
fun AppShell(vm: MainViewModel = viewModel(factory = MainViewModel.Factory)) {
    var screen by rememberSaveable { mutableStateOf(AppScreen.PICKER) }
    var lastShellScreen by rememberSaveable { mutableStateOf(AppScreen.PICKER) }
    // 每次导航递增，新页面据此把焦点放到自己的主要元素上（初值 1：启动时聚焦点歌）
    var focusToken by rememberSaveable { mutableIntStateOf(1) }
    val navigate: (AppScreen) -> Unit = { target ->
        if (target == AppScreen.KTV && vm.playback.value.song == null) vm.startPlayback()
        if (target != AppScreen.KTV) lastShellScreen = target
        screen = target
        focusToken++
    }
    val backToPicker: () -> Unit = { navigate(AppScreen.PICKER) }
    val toast by vm.toast.collectAsStateWithLifecycle()
    val queue by vm.queue.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val updateState by vm.updateState.collectAsStateWithLifecycle()
    val updateDialogRequested by vm.updateDialogRequested.collectAsStateWithLifecycle()
    val systemMotionAllowed = rememberSystemMotionAllowed()
    val motionEnabled = settings.animations && systemMotionAllowed

    // 启动 3s 后静默检查更新（遵循 12h 节流与开关；演唱页绝不强弹）
    LaunchedEffect(Unit) {
        delay(3_000)
        vm.checkForUpdates(manual = false)
    }
    val hasUpdateBadge = updateState.hasUpdateBadge
    val showUpdateDialog = updateDialogRequested && updateState.isDialogState

    BackHandler(enabled = screen != AppScreen.PICKER && screen != AppScreen.KTV) { backToPicker() }

    val isTouch = LocalIsTouch.current
    val density = LocalDensity.current
    val pickerFocus = remember { TvPickerFocus() }
    val rootPadding =
        if (isTouch) {
            Modifier.windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 12.dp, vertical = 8.dp)
        } else {
            Modifier.padding(horizontal = 48.dp, vertical = 27.dp)
        }

    CompositionLocalProvider(LocalMotionEnabled provides motionEnabled) {
        AnimatedContent(
            targetState = screen == AppScreen.KTV,
            modifier = Modifier.fillMaxSize(),
            transitionSpec = {
                if (!motionEnabled) {
                    EnterTransition.None togetherWith ExitTransition.None
                } else if (targetState) {
                    (
                        fadeIn(MotionTokens.tweenSpec(MotionTokens.EMPHASIZED_MS, MotionTokens.Emphasized, enabled = true)) +
                            scaleIn(
                                MotionTokens.tweenSpec(MotionTokens.EMPHASIZED_MS, MotionTokens.Emphasized, enabled = true),
                                initialScale = 0.96f,
                            )
                    ) togetherWith fadeOut(MotionTokens.tweenSpec(180, MotionTokens.Accelerate, enabled = true))
                } else {
                    fadeIn(MotionTokens.tweenSpec(MotionTokens.MEDIUM_MS, MotionTokens.Decelerate, enabled = true)) togetherWith
                        (
                            fadeOut(MotionTokens.tweenSpec(180, MotionTokens.Accelerate, enabled = true)) +
                                scaleOut(
                                    MotionTokens.tweenSpec(180, MotionTokens.Accelerate, enabled = true),
                                    targetScale = 0.97f,
                                )
                        )
                }
            },
            label = "appShellKtvTransition",
        ) { inKtv ->
            val shellActive = transition.targetState == EnterExitState.Visible
            Box(Modifier.fillMaxSize().blockFocusWhen(!shellActive)) {
                if (inKtv) {
                    CompositionLocalProvider(LocalPageActive provides shellActive) {
                        val lyric by vm.ktv.lyrics.collectAsStateWithLifecycle()
                        val lan by vm.lanState.collectAsStateWithLifecycle()
                        val levels by vm.ktv.levels.collectWhileActive(shellActive && motionEnabled && playback.playing, List(32) { 0f })
                        val song = playback.song
                        val coverRequest =
                            song
                                ?.takeIf { it.coverOffset != null && it.coverLength != null && it.coverMime != null }
                                ?.let { CoverRequest(it.id, it.modifiedMs) }
                        val artwork by rememberArtwork(coverRequest, vm.ktv::loadArtwork)
                        Music2KtvTheme {
                            KtvScreen(
                                state =
                                    KtvUiState(
                                        playback,
                                        song?.let { KtvTrackUiState(it.id, it.title, it.artist) },
                                        lyric,
                                        settings,
                                        queue,
                                        lan,
                                        levels,
                                    ),
                                actions = vm.ktv.actions,
                                active = shellActive,
                                onExit = backToPicker,
                                onPhone = { navigate(AppScreen.PHONE) },
                                artwork = artwork,
                            )
                        }
                    }
                } else {
                    val light = settings.lightTheme
                    Music2KtvTheme(light = light) {
                        GlassBackdrop(source = if (light) LightBackdrop else AppBackdrop, modifier = Modifier.fillMaxSize()) {
                            GlassModalHost {
                                Column(
                                    Modifier
                                        .fillMaxSize()
                                        .then(rootPadding)
                                        .blockFocusWhen(!shellActive || showUpdateDialog),
                                ) {
                                    TvHeader(lastShellScreen, queue.size, hasUpdateBadge, pickerFocus, toast, navigate)
                                    Spacer(Modifier.height(if (isTouch) 6.dp else UiTokens.CardPadding))
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        val pickerVisible = lastShellScreen == AppScreen.PICKER
                                        PickerLayer(
                                            visible = pickerVisible,
                                            active = pickerVisible && shellActive && !showUpdateDialog,
                                        ) {
                                            val pickerState by vm.picker.state.collectWhileActive(
                                                pickerVisible && shellActive && !showUpdateDialog,
                                                com.music2ktv.ui.picker
                                                    .PickerUiState(),
                                            )
                                            val lan by vm.lanState.collectWhileActive(
                                                pickerVisible && shellActive,
                                                com.music2ktv.data.lan
                                                    .LanState(),
                                            )
                                            TvPickerScreen(
                                                pickerState.copy(
                                                    queue = queue,
                                                    currentId = playback.queueId,
                                                    lan = lan,
                                                    lanAutoStart = settings.lanAutoStart,
                                                    toast = toast,
                                                ),
                                                vm.picker.actions,
                                                focusToken,
                                                pickerFocus,
                                                navigate,
                                            )
                                        }
                                        AnimatedContent(
                                            targetState = lastShellScreen,
                                            modifier = Modifier.fillMaxSize(),
                                            transitionSpec = {
                                                if (!motionEnabled) {
                                                    EnterTransition.None togetherWith ExitTransition.None
                                                } else {
                                                    val offsetPx = with(density) { 12.dp.roundToPx() }
                                                    (
                                                        fadeIn(
                                                            MotionTokens.tweenSpec(
                                                                MotionTokens.MEDIUM_MS,
                                                                MotionTokens.Decelerate,
                                                                enabled = true,
                                                            ),
                                                        ) +
                                                            slideInVertically(
                                                                MotionTokens.tweenSpec(
                                                                    MotionTokens.MEDIUM_MS,
                                                                    MotionTokens.Emphasized,
                                                                    enabled = true,
                                                                ),
                                                            ) { offsetPx }
                                                    ) togetherWith
                                                        fadeOut(MotionTokens.tweenSpec(130, MotionTokens.Accelerate, enabled = true))
                                                }
                                            },
                                            label = "appShellPageTransition",
                                        ) { page ->
                                            val pageActive =
                                                shellActive && transition.targetState == EnterExitState.Visible && !showUpdateDialog
                                            CompositionLocalProvider(LocalPageActive provides pageActive) {
                                                Box(Modifier.fillMaxSize().blockFocusWhen(!pageActive)) {
                                                    when (page) {
                                                        AppScreen.PICKER -> Unit
                                                        AppScreen.QUEUE ->
                                                            QueueScreen(
                                                                QueueUiState(queue, playback),
                                                                vm.queueActions,
                                                                focusToken,
                                                                onBack = backToPicker,
                                                                onPickSongs = backToPicker,
                                                                onPlay = {
                                                                    vm.startPlayback()
                                                                    navigate(AppScreen.KTV)
                                                                },
                                                            )
                                                        AppScreen.SOURCES -> {
                                                            val sourcesState by vm.sourcesDomain.state.collectWhileActive(
                                                                pageActive,
                                                                com.music2ktv.ui.sources
                                                                    .SourcesUiState(),
                                                            )
                                                            SourcesScreen(
                                                                sourcesState,
                                                                vm.sourcesDomain.actions,
                                                                focusToken,
                                                                onBack = backToPicker,
                                                            )
                                                        }
                                                        AppScreen.KTV -> Unit
                                                        AppScreen.PHONE -> {
                                                            val lan by vm.lanState.collectWhileActive(
                                                                pageActive,
                                                                com.music2ktv.data.lan
                                                                    .LanState(),
                                                            )
                                                            PhoneScreen(
                                                                PhoneUiState(lan, settings.lanAutoStart),
                                                                vm.phoneActions,
                                                                focusToken,
                                                                onBack = backToPicker,
                                                            )
                                                        }
                                                        AppScreen.MICROPHONE -> {
                                                            val microphone by vm.microphoneState.collectWhileActive(
                                                                pageActive,
                                                                com.music2ktv.data.audio
                                                                    .MicrophoneState(),
                                                            )
                                                            MicrophoneScreen(
                                                                MicrophoneUiState(microphone),
                                                                vm.microphoneActions,
                                                                focusToken,
                                                                onBack = backToPicker,
                                                            )
                                                        }
                                                        AppScreen.SETTINGS -> {
                                                            val settingsState by vm.settingsDomain.state.collectWhileActive(
                                                                pageActive,
                                                                com.music2ktv.ui.settings
                                                                    .SettingsUiState(),
                                                            )
                                                            SettingsScreen(
                                                                settingsState,
                                                                vm.settingsDomain.actions,
                                                                focusToken,
                                                                onBack = backToPicker,
                                                                onMicrophone = { navigate(AppScreen.MICROPHONE) },
                                                            )
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                    MiniPlayer(
                                        playback = playback,
                                        queueSize = queue.size,
                                        onTogglePlay = vm::togglePause,
                                        onOpenKtv = { navigate(AppScreen.KTV) },
                                        onOpenQueue = { navigate(AppScreen.QUEUE) },
                                        onOpenPicker = { navigate(AppScreen.PICKER) },
                                        upcoming = queue.firstOrNull(),
                                        playerFocus = if (!isTouch) pickerFocus.player else null,
                                        modifier = Modifier.padding(top = if (isTouch) 6.dp else UiTokens.CardPadding),
                                    )
                                }
                                UpdateDialog(
                                    visible = shellActive && showUpdateDialog,
                                    state = updateState,
                                    currentVersionName = vm.currentVersionName,
                                    onStartDownload = vm::startUpdateDownload,
                                    onCancelDownload = {
                                        vm.cancelUpdateDownload()
                                        focusToken++
                                    },
                                    onIgnoreRelease = {
                                        vm.ignoreUpdateRelease()
                                        focusToken++
                                    },
                                    onRequestPermission = { vm.requestInstallPermission() },
                                    onInstallReady = vm::installReadyApk,
                                    onDismiss = {
                                        vm.dismissUpdateDialog()
                                        focusToken++
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 保留点歌页的组合和滚动位置。退场后不放置子树，绘制和指针命中都会跳过它。 */
@Composable
private fun PickerLayer(
    visible: Boolean,
    active: Boolean,
    content: @Composable () -> Unit,
) {
    val motion = LocalMotionEnabled.current
    val opacity =
        animateFloatAsState(
            targetValue = if (visible) 1f else 0f,
            animationSpec =
                MotionTokens.tweenSpec(
                    if (visible) MotionTokens.MEDIUM_MS else 130,
                    if (visible) MotionTokens.Decelerate else MotionTokens.Accelerate,
                    motion,
                ),
            label = "pickerFade",
        )
    val offset =
        animateDpAsState(
            targetValue = if (visible) 0.dp else 12.dp,
            animationSpec = MotionTokens.tweenSpec(MotionTokens.MEDIUM_MS, MotionTokens.Emphasized, motion && visible),
            label = "pickerSlideIn",
        )
    Layout(
        content = {
            CompositionLocalProvider(LocalPageActive provides active) {
                Box(Modifier.fillMaxSize().blockFocusWhen(!active)) {
                    content()
                    // 淡出期间仍在绘制，立即拦住穿透其他页面空白处的点击。
                    if (!active) Box(Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { } })
                }
            }
        },
        modifier = Modifier.fillMaxSize().semantics { if (!active) hideFromAccessibility() },
    ) { measurables, constraints ->
        val page = measurables.single().measure(constraints)
        layout(page.width, page.height) {
            if (visible || (motion && opacity.value > 0f)) {
                page.placeWithLayer(0, 0) {
                    alpha = if (motion) opacity.value else 1f
                    translationY = if (motion && visible) offset.value.toPx() else 0f
                }
            }
        }
    }
}
