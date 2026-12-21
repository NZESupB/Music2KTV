package com.music2ktv.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import com.music2ktv.data.db.SourceType
import com.music2ktv.data.source.SourceInfo
import com.music2ktv.ui.components.GlassScrollPage
import com.music2ktv.ui.motion.LocalMotionEnabled
import com.music2ktv.ui.motion.LocalPageActive
import com.music2ktv.ui.motion.MotionTokens
import com.music2ktv.ui.motion.blockFocusWhen
import com.music2ktv.ui.sources.SourceFormSection
import com.music2ktv.ui.sources.SourceListSection
import com.music2ktv.ui.sources.SourcesActions
import com.music2ktv.ui.sources.SourcesUiState
import com.music2ktv.ui.theme.Music2KtvTheme

/** 数据源管理：列表（编辑/扫描/删除）+ 新增或编辑表单（本地卷、WebDAV、SMB）。 */
@Composable
fun SourcesScreen(
    state: SourcesUiState,
    actions: SourcesActions,
    focusToken: Int,
    onBack: () -> Unit,
) {
    var formOpen by rememberSaveable { mutableStateOf(false) }
    var editingId by rememberSaveable { mutableStateOf<Long?>(null) }
    var initializedEditingId by remember { mutableStateOf<Long?>(null) }
    val editing = remember(editingId, state.sources) { state.sources.firstOrNull { it.id == editingId } }
    var localToken by remember { mutableIntStateOf(0) }
    val openForm: (SourceInfo?) -> Unit = { source ->
        editingId = source?.id
        initializedEditingId = source?.id
        formOpen = true
        localToken++
        if (source == null) actions.onBeginAdd() else actions.onBeginEdit(source)
    }
    val closeForm: () -> Unit = {
        formOpen = false
        editingId = null
        initializedEditingId = null
        localToken++
        actions.onResetForm()
    }
    androidx.compose.runtime.LaunchedEffect(editingId, editing) {
        if (editingId != null && editing != null && initializedEditingId != editingId) {
            if (state.formState == com.music2ktv.ui.SourceFormState.Idle) actions.onBeginEdit(editing)
            initializedEditingId = editingId
        }
    }
    val handleBack: () -> Unit = { if (formOpen) closeForm() else onBack() }
    val parentActive = LocalPageActive.current
    BackHandler(enabled = parentActive && formOpen) { handleBack() }
    val focusKey = focusToken to localToken
    val motionEnabled = LocalMotionEnabled.current
    val density = LocalDensity.current
    AnimatedContent(
        targetState = formOpen,
        modifier = Modifier.fillMaxSize(),
        transitionSpec = {
            if (!motionEnabled) {
                EnterTransition.None togetherWith ExitTransition.None
            } else {
                val shiftPx = with(density) { 16.dp.roundToPx() }
                val sign = if (targetState) 1 else -1
                (
                    fadeIn(MotionTokens.tweenSpec(180, MotionTokens.Decelerate, enabled = true)) +
                        slideInHorizontally(MotionTokens.tweenSpec(180, MotionTokens.Emphasized, enabled = true)) { sign * shiftPx }
                ) togetherWith fadeOut(MotionTokens.tweenSpec(120, MotionTokens.Accelerate, enabled = true))
            }
        },
        label = "sourcesListFormTransition",
    ) { isForm ->
        val branchActive = parentActive && transition.targetState == EnterExitState.Visible
        CompositionLocalProvider(LocalPageActive provides branchActive) {
            Box(Modifier.fillMaxSize().blockFocusWhen(!branchActive)) {
                if (isForm) {
                    if (editingId == null || editing != null) {
                        SourceFormSection(state, actions, focusKey, editing, onBack = handleBack, onDone = closeForm)
                    } else {
                        GlassScrollPage(title = "编辑数据源", onBack = handleBack) {
                            Text("数据源信息尚未恢复或已删除，请返回列表重试。", style = androidx.tv.material3.MaterialTheme.typography.bodyMedium)
                        }
                    }
                } else {
                    SourceListSection(state, actions, focusKey, onBack = handleBack, onOpenForm = openForm)
                }
            }
        }
    }
}

@Preview(name = "数据源列表", widthDp = 960, heightDp = 540)
@Composable
private fun SourcesScreenPreview() {
    Music2KtvTheme {
        SourcesScreen(
            state =
                SourcesUiState(
                    sources =
                        listOf(
                            SourceInfo(1, SourceType.WEBDAV, "音乐网盘", "https://dav.example.com/音乐/", 120, null, null),
                            SourceInfo(2, SourceType.SMB, "客厅 NAS", "smb://192.168.1.10/music", 300, null, null),
                        ),
                ),
            actions = SourcesActions(),
            focusToken = 0,
            onBack = {},
        )
    }
}
