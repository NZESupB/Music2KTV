package com.music2ktv.engine.template

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

@Serializable
enum class BackgroundType {
    @SerialName("blurred_cover")
    BLURRED_COVER,

    @SerialName("gradient")
    GRADIENT,

    @SerialName("image")
    IMAGE,

    @SerialName("solid")
    SOLID,
}

@Serializable
enum class LyricLayout {
    /** 左侧圆形旋转封面 + 右侧多行歌词 + 封面氛围色背景 + 底部跳动音符。 */
    @SerialName("side_cover")
    SIDE_COVER,

    /** 经典 KTV 双行交替：上行左对齐、下行右对齐。 */
    @SerialName("classic_two_line")
    CLASSIC_TWO_LINE,

    /** 居中多行滚动，当前行高亮。 */
    @SerialName("center_scroll")
    CENTER_SCROLL,
}

@Serializable
enum class GlowLevel {
    @SerialName("none")
    NONE,

    @SerialName("medium")
    MEDIUM,

    @SerialName("strong")
    STRONG,
}

@Serializable
enum class SpectrumStyle {
    @SerialName("none")
    NONE,

    @SerialName("bars")
    BARS,

    @SerialName("ring")
    RING,
}

@Serializable
enum class LyricFont { SANS, SERIF, MONOSPACE }

@Serializable
enum class SongInfoPosition { TOP, BOTTOM, HIDDEN }

@Serializable
data class BackgroundSpec(
    val type: BackgroundType = BackgroundType.BLURRED_COVER,
    /** 渐变/纯色使用的颜色（#RRGGBB 或 #AARRGGBB），纯色取第一个。 */
    val colors: List<String> = listOf("#1C1046", "#0B0820"),
    /** type=image 时的图片地址（content:// 或数据源内路径）。 */
    val imageUri: String? = null,
    val particles: Boolean = true,
    /** 背景渐变缓慢流动。 */
    val animated: Boolean = true,
)

@Serializable
data class LyricStyle(
    val layout: LyricLayout = LyricLayout.CLASSIC_TWO_LINE,
    val fontSizeSp: Int = 64,
    val font: LyricFont = LyricFont.SANS,
    /** 已唱部分渐变色，至少一个。 */
    val sungColors: List<String> = listOf("#3FE0FF", "#FF4FD8"),
    val unsungColor: String = "#FFFFFF",
    val stroke: Boolean = true,
    val strokeColor: String = "#B3000000",
    val glow: GlowLevel = GlowLevel.NONE,
    val showTranslation: Boolean = false,
)

/** KTV 播放页模板；以 JSON 持久化，可在局域网页面导入导出。 */
@Serializable
data class KtvTemplate(
    val id: String,
    val name: String,
    val version: Int = CURRENT_VERSION,
    val builtin: Boolean = false,
    val background: BackgroundSpec = BackgroundSpec(),
    val lyric: LyricStyle = LyricStyle(),
    val spectrum: SpectrumStyle = SpectrumStyle.NONE,
    val songInfoPosition: SongInfoPosition = SongInfoPosition.TOP,
    val showNextSong: Boolean = true,
    val showQrCode: Boolean = true,
) {
    fun usesV2Features(): Boolean = lyric.layout == LyricLayout.SIDE_COVER

    fun withRequiredVersion(): KtvTemplate =
        if (usesV2Features() && version < CURRENT_VERSION) {
            copy(version = CURRENT_VERSION)
        } else {
            this
        }

    companion object {
        const val CURRENT_VERSION = 2
    }
}

/** 所有布局共用的「关闭动画即零能量」频谱判定。 */
object SpectrumLevels {
    fun effectiveEnergy(
        energy: Float,
        animate: Boolean,
    ): Float = if (animate) energy.coerceIn(0f, 1f) else 0f

    fun effectiveLevels(
        levels: List<Float>,
        animate: Boolean,
    ): List<Float> =
        if (animate) {
            levels.map { it.coerceIn(0f, 1f) }
        } else {
            List(levels.size) { 0f }
        }
}

data class LyricLineSlot(
    val lineIndex: Int,
    val isCurrent: Boolean,
    val weight: Float,
    val hasTranslation: Boolean,
)

data class LyricLayoutPlan(
    val visibleIndices: List<Int>,
    val activeFontSizeSp: Float,
    val translationFontSizeSp: Float,
    val translationMaxLines: Int,
    val lineSpacingDp: Float,
)

data class KtvSceneVerticalSpace(
    val topPadDp: Float,
    val bottomPadDp: Float,
    val notesBaselineFromBottomDp: Float,
    val compactNotes: Boolean,
)

/** 按可用高度、字体缩放与 HUD 占用收敛歌词字号与可见行，避免溢出或遮挡底栏。 */
object LyricLayoutMetrics {
    const val LINE_HEIGHT_FACTOR = 1.35f

    fun fitFontSizeSp(
        requestedSp: Int,
        availableHeightDp: Float,
        lineWeights: List<Float>,
        lineSpacingDp: Float = 8f,
        translationReserveDp: Float = 0f,
        minSp: Float = 18f,
        fontScale: Float = 1f,
    ): Float {
        if (lineWeights.isEmpty() || availableHeightDp <= 0f) return requestedSp.toFloat().coerceAtLeast(minSp)
        val scale = fontScale.coerceAtLeast(0.5f)
        val gaps = (lineWeights.size - 1).coerceAtLeast(0) * lineSpacingDp.coerceAtLeast(0f)
        val budget = (availableHeightDp - gaps - translationReserveDp.coerceAtLeast(0f)).coerceAtLeast(minSp * scale * LINE_HEIGHT_FACTOR)
        val weightSum = lineWeights.sum().coerceAtLeast(1f)
        val maxAllowed = budget / (LINE_HEIGHT_FACTOR * scale * weightSum)
        return minOf(requestedSp.toFloat(), maxAllowed).coerceAtLeast(minSp)
    }

    fun translationFontSizeSp(activeFontSizeSp: Float): Float = minOf(18f, activeFontSizeSp * 0.46f).coerceAtLeast(12f)

    /**
     * 计算预览或实际演唱下各垂直区域保留高度：
     * - 显式以 [isPreview] 区分预览与演唱，避免短屏手机演唱误落入预览分支；
     * - 把 [safeTopDp]/[safeBottomDp] 与实测/保底 HUD 高度（含触屏右上角二维码 [measuredTopEndHudDp]）纳入音符与歌词空间，
     *   确保音符、歌词与底栏、歌曲信息及二维码不重叠。
     */
    fun verticalInsets(
        isPreview: Boolean,
        isTouch: Boolean,
        isSideCover: Boolean,
        songInfoPosition: SongInfoPosition,
        viewportHeightDp: Float,
        safeTopDp: Float = 0f,
        safeBottomDp: Float = 0f,
        measuredTopHudDp: Float = 0f,
        measuredBottomHudDp: Float = 0f,
        measuredTopEndHudDp: Float = 0f,
    ): KtvSceneVerticalSpace {
        val compactNotes = isPreview && viewportHeightDp < 280f
        val notePeakAboveBaselineDp = if (compactNotes) 26f else 42f
        if (isPreview) {
            val topPadDp =
                when {
                    songInfoPosition == SongInfoPosition.TOP -> maxOf(measuredTopHudDp, if (compactNotes) 48f else 82f)
                    compactNotes -> 16f
                    else -> 24f
                }
            val bottomHudDp =
                if (songInfoPosition == SongInfoPosition.BOTTOM) {
                    maxOf(measuredBottomHudDp, if (compactNotes) 44f else 80f)
                } else {
                    0f
                }
            val notesBaseline =
                if (isSideCover) {
                    if (bottomHudDp > 0f) bottomHudDp + (if (compactNotes) 4f else 8f) else (if (compactNotes) 14f else 28f)
                } else {
                    bottomHudDp
                }
            val bottomPadDp =
                if (isSideCover) {
                    notesBaseline + notePeakAboveBaselineDp + 8f
                } else if (bottomHudDp > 0f) {
                    bottomHudDp + 8f
                } else {
                    if (compactNotes) 20f else 32f
                }
            return KtvSceneVerticalSpace(
                topPadDp = topPadDp,
                bottomPadDp = bottomPadDp,
                notesBaselineFromBottomDp = notesBaseline,
                compactNotes = compactNotes,
            )
        }
        val safeTop = safeTopDp.coerceAtLeast(0f)
        val safeBottom = safeBottomDp.coerceAtLeast(0f)
        val topHudFallback =
            when (songInfoPosition) {
                SongInfoPosition.TOP -> if (isTouch) 64f else 78f
                else -> if (isTouch) 16f else 24f
            }
        val baseTopHudDp =
            if (songInfoPosition == SongInfoPosition.TOP) {
                maxOf(measuredTopHudDp, topHudFallback) + 8f
            } else {
                topHudFallback
            }
        val topEndQrReserveDp = if (measuredTopEndHudDp > 0f) measuredTopEndHudDp + 8f else 0f
        val topPadDp = safeTop + maxOf(baseTopHudDp, topEndQrReserveDp)
        val bottomHudFallback =
            (if (isTouch) 64f else 66f) + (if (songInfoPosition == SongInfoPosition.BOTTOM) 58f else 0f)
        val effectiveBottomHudDp = maxOf(measuredBottomHudDp, bottomHudFallback)
        val notesBaseline = safeBottom + effectiveBottomHudDp + 8f
        val bottomPadDp =
            if (isSideCover) {
                notesBaseline + notePeakAboveBaselineDp + 8f
            } else {
                safeBottom + effectiveBottomHudDp + 12f
            }
        return KtvSceneVerticalSpace(
            topPadDp = topPadDp,
            bottomPadDp = bottomPadDp,
            notesBaselineFromBottomDp = notesBaseline,
            compactNotes = false,
        )
    }

    /**
     * 按真实可用高度、字体缩放及换行后的翻译高度分配可见行与字号；
     * 空间不足时依次裁减上下文行并收紧翻译最大行数，优先保障当前行与翻译完整显示。
     */
    fun plan(
        requestedSp: Int,
        availableHeightDp: Float,
        fontScale: Float = 1f,
        candidates: List<LyricLineSlot>,
        minReadableSp: Float = 14f,
        minEmergencySp: Float = 6f,
        measureTranslationDp: (lineIndex: Int, translationSp: Float, maxLines: Int) -> Float = { _, _, _ -> 0f },
    ): LyricLayoutPlan {
        if (candidates.isEmpty() || availableHeightDp <= 0f) {
            return LyricLayoutPlan(emptyList(), minReadableSp, 12f, 0, 0f)
        }
        val scale = fontScale.coerceAtLeast(0.5f)
        val preferredSpacing = if (availableHeightDp < 180f) 4f else 8f
        val subsets = candidateSubsets(candidates)
        val hasAnyTranslation = candidates.any { it.hasTranslation }

        fun transSpFor(
            activeSp: Float,
            allowTransShrink: Boolean,
        ): Float {
            val normal = translationFontSizeSp(activeSp)
            return if (allowTransShrink) {
                minOf(normal, (activeSp * 0.65f).coerceAtLeast(minEmergencySp))
            } else {
                normal
            }
        }

        fun fitAttempt(
            slots: List<LyricLineSlot>,
            maxTransLines: Int,
            spacingDp: Float,
            floorSp: Float,
            allowTransShrink: Boolean,
        ): LyricLayoutPlan? {
            val weightSum = slots.sumOf { it.weight.toDouble() }.toFloat().coerceAtLeast(0.5f)
            val gaps = (slots.size - 1).coerceAtLeast(0) * spacingDp.coerceAtLeast(0f)
            val transSlots = if (maxTransLines > 0) slots.filter { it.hasTranslation } else emptyList()

            fun totalHeight(activeSp: Float): Float {
                val transSp = transSpFor(activeSp, allowTransShrink)
                val transHeight =
                    if (transSlots.isEmpty()) {
                        0f
                    } else {
                        val perTransGap = spacingDp.coerceAtLeast(0f)
                        transSlots
                            .sumOf {
                                measureTranslationDp(it.lineIndex, transSp, maxTransLines).toDouble() + perTransGap
                            }.toFloat()
                    }
                return activeSp * scale * LINE_HEIGHT_FACTOR * weightSum + gaps + transHeight
            }

            val maxReq = requestedSp.toFloat().coerceAtLeast(floorSp)
            if (totalHeight(maxReq) <= availableHeightDp + 0.01f) {
                return LyricLayoutPlan(
                    visibleIndices = slots.map { it.lineIndex },
                    activeFontSizeSp = maxReq,
                    translationFontSizeSp = transSpFor(maxReq, allowTransShrink),
                    translationMaxLines = if (transSlots.isNotEmpty()) maxTransLines else 0,
                    lineSpacingDp = spacingDp,
                )
            }
            if (totalHeight(floorSp) > availableHeightDp + 0.01f) return null
            var lo = floorSp
            var hi = maxReq
            repeat(14) {
                val mid = (lo + hi) * 0.5f
                if (totalHeight(mid) <= availableHeightDp + 0.01f) lo = mid else hi = mid
            }
            return LyricLayoutPlan(
                visibleIndices = slots.map { it.lineIndex },
                activeFontSizeSp = lo,
                translationFontSizeSp = transSpFor(lo, allowTransShrink),
                translationMaxLines = if (transSlots.isNotEmpty()) maxTransLines else 0,
                lineSpacingDp = spacingDp,
            )
        }

        if (hasAnyTranslation) {
            for (subset in subsets) {
                val transCapOptions =
                    if (subset.size == 1) {
                        listOf(3, 2, 1)
                    } else {
                        listOf(3, 2)
                    }
                for (cap in transCapOptions) {
                    val spacing = if (subset.size == 1 && cap == 1) minOf(preferredSpacing, 4f) else preferredSpacing
                    fitAttempt(subset, cap, spacing, minReadableSp, allowTransShrink = false)?.let { return it }
                }
            }
            // 极小视口或超大字体缩放下优先保住当前行与至少 1–2 行翻译，按比例缩放到实际可用高度内
            val primary = subsets.last()
            for (cap in listOf(2, 1)) {
                fitAttempt(primary, cap, minOf(preferredSpacing, 2f), minEmergencySp, allowTransShrink = true)?.let { return it }
            }
            fitAttempt(primary, 0, 0f, minEmergencySp, allowTransShrink = true)?.let { return it }
        } else {
            for (subset in subsets) {
                fitAttempt(subset, 0, preferredSpacing, minReadableSp, allowTransShrink = false)?.let { return it }
            }
            val primary = subsets.last()
            fitAttempt(primary, 0, 0f, minEmergencySp, allowTransShrink = false)?.let { return it }
        }

        val fallbackSlots = subsets.last()
        val weightSum = fallbackSlots.sumOf { it.weight.toDouble() }.toFloat().coerceAtLeast(0.5f)
        val emergencySp = (availableHeightDp / (scale * LINE_HEIGHT_FACTOR * weightSum)).coerceAtLeast(1f)
        return LyricLayoutPlan(
            visibleIndices = fallbackSlots.map { it.lineIndex },
            activeFontSizeSp = emergencySp,
            translationFontSizeSp = minEmergencySp,
            translationMaxLines = 0,
            lineSpacingDp = 0f,
        )
    }

    private fun candidateSubsets(candidates: List<LyricLineSlot>): List<List<LyricLineSlot>> {
        val primary = candidates.filter { it.isCurrent }.ifEmpty { candidates.take(1) }
        return when {
            candidates.size == 3 && !candidates[0].isCurrent && candidates[1].isCurrent && !candidates[2].isCurrent ->
                listOf(candidates, listOf(candidates[1], candidates[2]), primary)
            candidates.size == 3 && candidates[0].isCurrent ->
                listOf(candidates, candidates.take(2), primary)
            candidates.size > primary.size ->
                listOf(candidates, primary)
            else -> listOf(candidates)
        }
    }
}

object TemplateCodec {
    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

    private val colorPattern = Regex("^#([0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")

    fun encode(template: KtvTemplate): String {
        validate(template)
        return json.encodeToString(KtvTemplate.serializer(), template)
    }

    /** 解析并校验；格式错误时抛出 [IllegalArgumentException]，消息可直接展示给用户。 */
    fun decode(text: String): KtvTemplate {
        val t =
            try {
                json.decodeFromString(KtvTemplate.serializer(), text)
            } catch (e: SerializationException) {
                throw IllegalArgumentException("模板 JSON 格式错误：${e.message}", e)
            }
        validate(t)
        return t
    }

    fun validate(t: KtvTemplate) {
        require(t.id.isNotBlank() && t.id.length <= 128) { "模板 id 需为 1..128 个字符" }
        require(t.name.isNotBlank() && t.name.length <= 80) { "模板名称需为 1..80 个字符" }
        require(t.version in 1..KtvTemplate.CURRENT_VERSION) { "不支持的模板版本：${t.version}" }
        require(!t.usesV2Features() || t.version >= KtvTemplate.CURRENT_VERSION) {
            "左侧封面布局需要模板版本 ${KtvTemplate.CURRENT_VERSION}（当前为 ${t.version}）"
        }
        require(t.background.colors.size in 1..8) { "背景颜色需为 1..8 个" }
        require(t.lyric.sungColors.size in 1..8) { "已唱颜色需为 1..8 个" }
        require(t.lyric.fontSizeSp in 24..160) { "字号需在 24..160 之间：${t.lyric.fontSizeSp}" }
        val colors = t.background.colors + t.lyric.sungColors + t.lyric.unsungColor + t.lyric.strokeColor
        colors.forEach { require(colorPattern.matches(it)) { "颜色格式应为 #RRGGBB 或 #AARRGGBB：$it" } }
        if (t.background.type == BackgroundType.IMAGE) require(!t.background.imageUri.isNullOrBlank()) { "图片背景需要 imageUri" }
    }

    /** `#RRGGBB` / `#AARRGGBB` → ARGB。 */
    fun parseColor(hex: String): Long {
        require(colorPattern.matches(hex)) { "颜色格式应为 #RRGGBB 或 #AARRGGBB：$hex" }
        val v = hex.substring(1).toLong(16)
        return if (hex.length == 7) 0xFF000000L or v else v
    }
}

object BuiltinTemplates {
    val CLASSIC =
        KtvTemplate(
            id = "builtin.classic",
            name = "经典 KTV",
            builtin = true,
            background = BackgroundSpec(type = BackgroundType.BLURRED_COVER, particles = true),
            lyric = LyricStyle(layout = LyricLayout.SIDE_COVER, fontSizeSp = 64, showTranslation = true),
        )

    val SCROLLING =
        KtvTemplate(
            id = "builtin.scrolling",
            name = "滚动歌词",
            builtin = true,
            background = BackgroundSpec(type = BackgroundType.GRADIENT, colors = listOf("#2B1A5C", "#0B0820", "#12324A")),
            lyric =
                LyricStyle(
                    layout = LyricLayout.SIDE_COVER,
                    fontSizeSp = 56,
                    sungColors = listOf("#FFD84F", "#FF7A4F"),
                    unsungColor = "#B9B4D6",
                    stroke = false,
                    showTranslation = true,
                ),
            spectrum = SpectrumStyle.BARS,
        )

    val NEON =
        KtvTemplate(
            id = "builtin.neon",
            name = "霓虹频谱",
            builtin = true,
            background = BackgroundSpec(type = BackgroundType.SOLID, colors = listOf("#05020F"), particles = false),
            lyric =
                LyricStyle(
                    layout = LyricLayout.SIDE_COVER,
                    fontSizeSp = 60,
                    sungColors = listOf("#FF4FD8", "#3FE0FF"),
                    glow = GlowLevel.STRONG,
                    showTranslation = true,
                ),
            spectrum = SpectrumStyle.RING,
        )

    val ALL = listOf(CLASSIC, SCROLLING, NEON)
}
