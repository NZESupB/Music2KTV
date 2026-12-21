package com.music2ktv.ui.ktv

internal const val LYRIC_TRUNCATION_NOTICE = "歌词内容异常过长，已仅展示前段，建议切换其他歌词"

internal data class KtvStageVerticalSpace(
    val topPadDp: Float,
    val bottomPadDp: Float,
    val notesBaselineFromBottomDp: Float,
    val compactNotes: Boolean,
)

internal fun ktvStageVerticalSpace(
    isTouch: Boolean,
    viewportHeightDp: Float,
    safeTopDp: Float,
    safeBottomDp: Float,
    measuredBottomHudDp: Float,
): KtvStageVerticalSpace {
    val safeTop = safeTopDp.coerceAtLeast(0f)
    val safeBottom = safeBottomDp.coerceAtLeast(0f)
    val topPadDp = safeTop + (if (isTouch) 12f else 27f)
    val compactNotes = isTouch || viewportHeightDp < 380f
    val notePeakAboveBaselineDp = if (compactNotes) 24f else 36f
    val bottomHudFallback = if (isTouch) 64f else 66f
    val effectiveBottomHudDp = maxOf(measuredBottomHudDp, bottomHudFallback)
    val notesBaseline = safeBottom + effectiveBottomHudDp + 6f
    return KtvStageVerticalSpace(
        topPadDp = topPadDp,
        bottomPadDp = notesBaseline + notePeakAboveBaselineDp + 6f,
        notesBaselineFromBottomDp = notesBaseline,
        compactNotes = compactNotes,
    )
}
