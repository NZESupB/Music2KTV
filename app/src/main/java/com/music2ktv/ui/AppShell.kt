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
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.hideFromAccessibility
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.data.update.UpdateState
import com.music2ktv.ui.components.MiniPlayer
import com.music2ktv.ui.components.ToastHost
import com.music2ktv.ui.components.UpdateDialog
import com.music2ktv.ui.components.isDialogState
import com.music2ktv.ui.glass.BackdropSource
import com.music2ktv.ui.glass.Blob
import com.music2ktv.ui.glass.GlassBackdrop
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.motion.rememberSystemMotionAllowed
import com.music2ktv.ui.screens.KtvScreen
import com.music2ktv.ui.screens.MicrophoneScreen
import com.music2ktv.ui.screens.PhoneScreen
import com.music2ktv.ui.screens.QueueScreen
import com.music2ktv.ui.screens.SettingsScreen
import com.music2ktv.ui.screens.SourcesScreen
import com.music2ktv.ui.screens.TouchPickerScreen
import com.music2ktv.ui.screens.TvHeader
import com.music2ktv.ui.screens.TvPickerFocus
import com.music2ktv.ui.screens.TvPickerScreen
import com.music2ktv.ui.theme.Music2KtvTheme
import com.music2ktv.ui.theme.Palette
import com.music2ktv.ui.theme.UiTokens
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
    // Android 8+ 从系统未知来源授权页返回时自动继续安装
    LifecycleResumeEffect(Unit) {
        vm.onUpdateResume()
        onPauseOrDispose { }
    }

    val hasUpdateBadge =
        updateState is UpdateState.Available ||
            updateState is UpdateState.Downloading ||
            updateState is UpdateState.Verifying ||
            updateState is UpdateState.NeedsInstallPermission ||
            updateState is UpdateState.ReadyToInstall
    val showUpdateDialog = updateDialogRequested && updateState.isDialogState()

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
                        KtvScreen(
                            vm = vm,
                            active = shellActive,
                            onExit = backToPicker,
                            onPhone = { navigate(AppScreen.PHONE) },
                        )
                    }
                } else {
                    val light = !isTouch && settings.lightTheme
                    Music2KtvTheme(light = light) {
                        GlassBackdrop(source = if (light) LightBackdrop else AppBackdrop, modifier = Modifier.fillMaxSize()) {
                            Row(
                                Modifier
                                    .fillMaxSize()
                                    .then(rootPadding)
                                    .blockFocusWhen(!shellActive || showUpdateDialog),
                            ) {
                                if (isTouch) {
                                    NavRail(lastShellScreen, queue.size, hasUpdateBadge, navigate)
                                    Spacer(Modifier.width(12.dp))
                                }
                                Column(Modifier.weight(1f).fillMaxHeight()) {
                                    if (!isTouch) {
                                        TvHeader(lastShellScreen, queue.size, hasUpdateBadge, pickerFocus, toast, navigate)
                                        Spacer(Modifier.height(UiTokens.CardPadding))
                                    }
                                    Box(Modifier.weight(1f).fillMaxWidth()) {
                                        val pickerVisible = lastShellScreen == AppScreen.PICKER
                                        PickerLayer(
                                            visible = pickerVisible,
                                            active = pickerVisible && shellActive && !showUpdateDialog,
                                        ) {
                                            if (isTouch) {
                                                TouchPickerScreen(vm)
                                            } else {
                                                TvPickerScreen(vm, focusToken, pickerFocus, queue, playback.queueId, navigate)
                                            }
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
                                                                vm,
                                                                focusToken,
                                                                onBack = backToPicker,
                                                                onPickSongs = backToPicker,
                                                                onPlay = {
                                                                    vm.startPlayback()
                                                                    navigate(AppScreen.KTV)
                                                                },
                                                            )
                                                        AppScreen.SOURCES -> SourcesScreen(vm, focusToken, onBack = backToPicker)
                                                        AppScreen.KTV -> Unit
                                                        AppScreen.PHONE -> PhoneScreen(vm, focusToken, onBack = backToPicker)
                                                        AppScreen.MICROPHONE -> MicrophoneScreen(vm, focusToken, onBack = backToPicker)
                                                        AppScreen.SETTINGS ->
                                                            SettingsScreen(
                                                                vm,
                                                                focusToken,
                                                                onBack = backToPicker,
                                                                onMicrophone = { navigate(AppScreen.MICROPHONE) },
                                                            )
                                                    }
                                                }
                                            }
                                        }
                                        if (isTouch) {
                                            ToastHost(toast, Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp))
                                        }
                                    }
                                    MiniPlayer(
                                        playback = playback,
                                        queueSize = queue.size,
                                        onTogglePlay = vm.player::togglePause,
                                        onOpenKtv = { navigate(AppScreen.KTV) },
                                        onOpenQueue = { navigate(AppScreen.QUEUE) },
                                        onOpenPicker = { navigate(AppScreen.PICKER) },
                                        upcoming = if (!isTouch) queue.firstOrNull() else null,
                                        playerFocus = if (!isTouch) pickerFocus.player else null,
                                        modifier = Modifier.padding(top = if (isTouch) 6.dp else UiTokens.CardPadding),
                                    )
                                }
                            }
                            UpdateDialog(
                                visible = shellActive && showUpdateDialog,
                                state = updateState,
                                currentVersionName = vm.updates.currentVersionName,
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

@Composable
private fun NavRail(
    current: AppScreen,
    queueSize: Int,
    hasUpdateBadge: Boolean,
    onSelect: (AppScreen) -> Unit,
) {
    val isTouch = LocalIsTouch.current
    val motionEnabled = LocalMotionEnabled.current
    val columnModifier =
        Modifier
            .padding(if (isTouch) 8.dp else 10.dp)
            .let { if (isTouch) it.verticalScroll(rememberScrollState()) else it }
    GlassPanel(Modifier.width(UiTokens.navRailWidth(isTouch)).fillMaxHeight()) {
        Column(columnModifier, verticalArrangement = Arrangement.spacedBy(if (isTouch) 4.dp else 6.dp)) {
            Text(
                text = "Music2KTV",
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                softWrap = false,
                modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            )
            Spacer(Modifier.height(4.dp))
            NAV_ITEMS.forEach { item ->
                val isSelected = item == current
                val label = if (item == AppScreen.QUEUE && queueSize > 0) "${item.label} $queueSize" else item.label
                val indicatorProgress =
                    animateFloatAsState(
                        targetValue = if (isSelected) 1f else 0f,
                        animationSpec =
                            MotionTokens.tweenSpec(
                                baseMs = if (isSelected) 180 else 120,
                                easing = if (isSelected) MotionTokens.Decelerate else MotionTokens.Accelerate,
                                enabled = motionEnabled,
                            ),
                        label = "navIndicator_${item.name}",
                    )
                GlassSurface(
                    onClick = { onSelect(item) },
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(UiTokens.navItemHeight(isTouch))
                            // 侧栏首尾不向上/下越界，避免焦点按几何就近跳进内容区
                            .focusProperties {
                                if (item == NAV_ITEMS.first()) up = FocusRequester.Cancel
                                if (item == NAV_ITEMS.last()) down = FocusRequester.Cancel
                            },
                    style = GlassStyles.Capsule,
                    selected = isSelected,
                ) {
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 6.dp)
                            .width(3.dp)
                            .height(14.dp)
                            .graphicsLayer {
                                val p = indicatorProgress.value
                                alpha = p
                                scaleY = 0.2f + 0.8f * p
                            }.clip(RoundedCornerShape(percent = 50))
                            .background(Palette.Magenta),
                    )
                    Text(
                        text = label,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier =
                            Modifier
                                .align(Alignment.CenterStart)
                                .padding(
                                    start = 16.dp,
                                    end = if (item == AppScreen.SETTINGS && hasUpdateBadge) 24.dp else 12.dp,
                                ),
                    )
                    if (item == AppScreen.SETTINGS && hasUpdateBadge) {
                        Box(
                            Modifier
                                .align(Alignment.CenterEnd)
                                .padding(end = 10.dp)
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(Palette.Cyan),
                        )
                    }
                }
            }
        }
    }
}

/** 全局背景：深色渐变 + 品牌色大光晕，供玻璃层模糊。 */
internal val AppBackdrop =
    BackdropSource.Gradient(
        colors = listOf(Palette.BgTop, Palette.BgBottom, Color(0xFF12324A)),
        blobs =
            listOf(
                Blob(0.18f, 0.30f, 0.30f, Palette.Magenta.copy(alpha = 0.50f)),
                Blob(0.82f, 0.72f, 0.34f, Palette.NeonCyan.copy(alpha = 0.36f)),
                Blob(0.56f, 0.12f, 0.22f, Palette.Violet.copy(alpha = 0.50f)),
                Blob(0.10f, 0.88f, 0.16f, Palette.NeonAmber.copy(alpha = 0.40f)),
            ),
    )

internal val LightBackdrop =
    BackdropSource.Gradient(
        colors = listOf(Palette.Paper, Color(0xFFE8E3FF), Palette.Paper),
        blobs =
            listOf(
                Blob(0.04f, 0.05f, 0.52f, Palette.Magenta.copy(alpha = 0.18f)),
                Blob(0.98f, 0.94f, 0.48f, Palette.NeonCyan.copy(alpha = 0.28f)),
            ),
    )
