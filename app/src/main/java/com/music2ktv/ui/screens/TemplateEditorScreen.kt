package com.music2ktv.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.music2ktv.engine.lyrics.LrcParser
import com.music2ktv.engine.template.BackgroundType
import com.music2ktv.engine.template.GlowLevel
import com.music2ktv.engine.template.LyricFont
import com.music2ktv.engine.template.LyricLayout
import com.music2ktv.engine.template.SongInfoPosition
import com.music2ktv.engine.template.SpectrumStyle
import com.music2ktv.ui.LocalIsTouch
import com.music2ktv.ui.MainViewModel
import com.music2ktv.ui.components.CapsuleButton
import com.music2ktv.ui.components.GlassTextField
import com.music2ktv.ui.components.TouchBackButton
import com.music2ktv.ui.components.rememberFocusOn
import com.music2ktv.ui.glass.GlassPanel
import com.music2ktv.ui.glass.GlassStyles
import com.music2ktv.ui.glass.GlassSurface
import com.music2ktv.ui.ktv.KtvScene
import com.music2ktv.ui.ktv.rememberArtwork
import android.view.KeyEvent as AndroidKeyEvent

private val previewLyrics = LrcParser.parse("[00:00.00]让音乐点亮今晚\n[00:04.00]一起唱出心中的旋律\n[00:08.00]每一个字都有光\n[00:12.00]把快乐留在这里\n[00:16.00]")
private val colorPairs = listOf(listOf("#3FE0FF", "#FF4FD8"), listOf("#FFD84F", "#FF7A4F"), listOf("#FFFFFF", "#8CFFB0"))
private val backgrounds = listOf(listOf("#1C1046", "#0B0820"), listOf("#12324A", "#06211C"), listOf("#451124", "#130817"))

private enum class TemplateAction { SWITCH, RESET }

@Composable
fun TemplateEditorScreen(
    vm: MainViewModel,
    focusToken: Int,
    onBack: () -> Unit,
    onDirtyChange: (Boolean) -> Unit,
) {
    val selected by vm.template.collectAsStateWithLifecycle()
    val playback by vm.playback.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    var draft by remember(selected) { mutableStateOf(selected) }
    var confirmation by remember { mutableStateOf<TemplateAction?>(null) }
    val isTouch = LocalIsTouch.current
    val dirty = draft != selected
    LaunchedEffect(dirty) { onDirtyChange(dirty) }
    val first = rememberFocusOn(focusToken)
    val art by rememberArtwork(vm.artwork, playback.song, draft.background, loadCover = draft.lyric.layout == LyricLayout.SIDE_COVER)
    var time by remember { mutableLongStateOf(0) }
    LaunchedEffect(settings.animations) {
        if (settings.animations) {
            val start = withFrameNanos { it }
            while (true) withFrameNanos { time = (it - start) / 1_000_000 % 16_000 }
        } else {
            time = 2_000
        }
    }
    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            TouchBackButton(onBack)
            Text("模板编辑${if (dirty) " · 未保存" else ""}", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            CapsuleButton(
                "切换模板",
                { if (dirty) confirmation = TemplateAction.SWITCH else vm.cycleTemplate() },
                Modifier.focusRequester(first),
            )
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(
                Modifier.width(if (isTouch) 244.dp else 230.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                GlassTextField(draft.name, { draft = draft.copy(name = it.take(80)) }, "名称")
                PropertyRow("背景", backgroundName(draft.background.type)) { d ->
                    draft =
                        draft.copy(background = draft.background.copy(type = cycle(BackgroundType.entries, draft.background.type, d)))
                }
                if (draft.background.type == BackgroundType.IMAGE) {
                    GlassTextField(draft.background.imageUri.orEmpty(), {
                        draft =
                            draft.copy(background = draft.background.copy(imageUri = it))
                    }, "图片", placeholder = "https:// 或本地路径")
                }
                PropertyRow("背景配色", "切换") { d ->
                    draft =
                        draft.copy(background = draft.background.copy(colors = cycle(backgrounds, draft.background.colors, d)))
                }
                PropertyRow("背景流动", onOff(draft.background.animated)) {
                    draft =
                        draft.copy(background = draft.background.copy(animated = !draft.background.animated))
                }
                PropertyRow("粒子", onOff(draft.background.particles)) {
                    draft =
                        draft.copy(background = draft.background.copy(particles = !draft.background.particles))
                }
                PropertyRow(
                    "布局",
                    when (draft.lyric.layout) {
                        LyricLayout.SIDE_COVER -> "左侧封面"
                        LyricLayout.CLASSIC_TWO_LINE -> "经典双行"
                        LyricLayout.CENTER_SCROLL -> "居中滚动"
                    },
                ) {
                    draft =
                        draft
                            .copy(lyric = draft.lyric.copy(layout = cycle(LyricLayout.entries, draft.lyric.layout, it)))
                            .withRequiredVersion()
                }
                PropertyRow("字号", "${draft.lyric.fontSizeSp}sp") {
                    draft =
                        draft.copy(lyric = draft.lyric.copy(fontSizeSp = (draft.lyric.fontSizeSp + it * 4).coerceIn(24, 160)))
                }
                PropertyRow(
                    "字体",
                    when (draft.lyric.font) {
                        LyricFont.SANS -> "黑体"
                        LyricFont.SERIF -> "衬线"
                        LyricFont.MONOSPACE -> "等宽"
                    },
                ) {
                    draft =
                        draft.copy(lyric = draft.lyric.copy(font = cycle(LyricFont.entries, draft.lyric.font, it)))
                }
                PropertyRow("已唱配色", "切换") {
                    draft =
                        draft.copy(lyric = draft.lyric.copy(sungColors = cycle(colorPairs, draft.lyric.sungColors, it)))
                }
                PropertyRow("未唱颜色", draft.lyric.unsungColor) {
                    draft =
                        draft.copy(
                            lyric =
                                draft.lyric.copy(
                                    unsungColor = cycle(listOf("#FFFFFF", "#B9B4D6", "#FFE8AE"), draft.lyric.unsungColor, it),
                                ),
                        )
                }
                PropertyRow("描边", onOff(draft.lyric.stroke)) { draft = draft.copy(lyric = draft.lyric.copy(stroke = !draft.lyric.stroke)) }
                PropertyRow("描边颜色", draft.lyric.strokeColor) {
                    draft =
                        draft.copy(
                            lyric =
                                draft.lyric.copy(
                                    strokeColor = cycle(listOf("#B3000000", "#FF211438", "#FF000000"), draft.lyric.strokeColor, it),
                                ),
                        )
                }
                PropertyRow(
                    "发光",
                    when (draft.lyric.glow) {
                        GlowLevel.NONE -> "关"
                        GlowLevel.MEDIUM -> "柔和"
                        GlowLevel.STRONG -> "强"
                    },
                ) {
                    draft =
                        draft.copy(lyric = draft.lyric.copy(glow = cycle(GlowLevel.entries, draft.lyric.glow, it)))
                }
                PropertyRow("翻译", onOff(draft.lyric.showTranslation)) {
                    draft =
                        draft.copy(lyric = draft.lyric.copy(showTranslation = !draft.lyric.showTranslation))
                }
                PropertyRow(
                    "频谱",
                    when (draft.spectrum) {
                        SpectrumStyle.NONE -> "关"
                        SpectrumStyle.BARS -> "条形"
                        SpectrumStyle.RING -> "环形"
                    },
                ) {
                    draft =
                        draft.copy(spectrum = cycle(SpectrumStyle.entries, draft.spectrum, it))
                }
                PropertyRow(
                    "歌曲信息",
                    when (draft.songInfoPosition) {
                        SongInfoPosition.TOP -> "顶部"
                        SongInfoPosition.BOTTOM -> "底部"
                        SongInfoPosition.HIDDEN -> "隐藏"
                    },
                ) {
                    draft =
                        draft.copy(songInfoPosition = cycle(SongInfoPosition.entries, draft.songInfoPosition, it))
                }
                PropertyRow("下一首", onOff(draft.showNextSong)) { draft = draft.copy(showNextSong = !draft.showNextSong) }
                PropertyRow("二维码", onOff(draft.showQrCode)) { draft = draft.copy(showQrCode = !draft.showQrCode) }
            }
            Column(
                Modifier.weight(1f).let { if (isTouch) it.verticalScroll(rememberScrollState()) else it },
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(16f / 9f).clipToBounds()) {
                    val scale = maxWidth / 960.dp
                    val density = LocalDensity.current
                    CompositionLocalProvider(LocalDensity provides Density(density.density * scale, density.fontScale)) {
                        KtvScene(
                            draft,
                            previewLyrics,
                            { time },
                            List(32) { (it % 7 + 1) / 8f },
                            Modifier.fillMaxSize(),
                            bitmap = art.bitmap,
                            cover = art.cover,
                            ambient = art.ambient,
                            animate = settings.animations,
                            isPreview = true,
                        ) {
                            if (draft.songInfoPosition !=
                                SongInfoPosition.HIDDEN
                            ) {
                                Text(
                                    "预览 · Music2KTV",
                                    modifier =
                                        Modifier
                                            .align(
                                                if (draft.songInfoPosition ==
                                                    SongInfoPosition.TOP
                                                ) {
                                                    Alignment.TopStart
                                                } else {
                                                    Alignment.BottomStart
                                                },
                                            ).padding(48.dp),
                                    style = MaterialTheme.typography.titleLarge,
                                )
                            }
                        }
                    }
                }
                Text(
                    art.error ?: if (isTouch) {
                        "点 − / + 调整属性；JSON 可在手机端精确编辑颜色。"
                    } else {
                        "↑↓选属性 · ←→改值 · OK 切换；JSON 可在手机端精确编辑颜色。"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CapsuleButton("保存", { vm.saveTemplate(draft) })
                    CapsuleButton("复制", { vm.copyTemplate(draft) })
                    CapsuleButton(if (selected.builtin) "重置" else "删除副本", { confirmation = TemplateAction.RESET })
                }
                confirmation?.let { action ->
                    Dialog(onDismissRequest = {
                        confirmation = null
                        if (!isTouch) first.requestFocus()
                    }) {
                        val cancel = rememberFocusOn(action)
                        GlassPanel(style = GlassStyles.Sheet) {
                            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                Text(
                                    if (action ==
                                        TemplateAction.SWITCH
                                    ) {
                                        "放弃未保存的修改并切换模板？"
                                    } else {
                                        "确认${if (selected.builtin) "恢复内置模板" else "删除此副本"}？"
                                    },
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    CapsuleButton("取消", {
                                        confirmation = null
                                        if (!isTouch) first.requestFocus()
                                    }, Modifier.focusRequester(cancel))
                                    CapsuleButton("确认", {
                                        if (!isTouch) first.requestFocus()
                                        confirmation = null
                                        if (action == TemplateAction.SWITCH) {
                                            vm.cycleTemplate()
                                        } else {
                                            draft = selected
                                            vm.resetTemplate(selected.id)
                                        }
                                    })
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PropertyRow(
    label: String,
    value: String,
    change: (Int) -> Unit,
) {
    if (LocalIsTouch.current) {
        GlassPanel(Modifier.fillMaxWidth().heightIn(min = 52.dp), style = GlassStyles.Card) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    Text(value, style = MaterialTheme.typography.bodyMedium, maxLines = 1)
                }
                CapsuleButton("−", { change(-1) })
                CapsuleButton("+", { change(1) })
            }
        }
        return
    }
    GlassSurface(
        onClick = { change(1) },
        modifier =
            Modifier.fillMaxWidth().height(38.dp).onPreviewKeyEvent {
                val code = it.nativeKeyEvent.keyCode
                if (code == AndroidKeyEvent.KEYCODE_DPAD_LEFT || code == AndroidKeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (it.type == KeyEventType.KeyDown) change(if (code == AndroidKeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                    true
                } else {
                    false
                }
            },
    ) {
        Row(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
            Text("‹ $value ›", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun <T> cycle(
    values: List<T>,
    current: T,
    direction: Int,
): T =
    values[
        Math.floorMod(
            values.indexOf(current).coerceAtLeast(0) + direction,
            values.size,
        ),
    ]

private fun onOff(value: Boolean): String = if (value) "开" else "关"

private fun backgroundName(type: BackgroundType): String =
    when (type) {
        BackgroundType.BLURRED_COVER -> "模糊封面"
        BackgroundType.GRADIENT -> "渐变"
        BackgroundType.IMAGE -> "图片"
        BackgroundType.SOLID -> "纯色"
    }
