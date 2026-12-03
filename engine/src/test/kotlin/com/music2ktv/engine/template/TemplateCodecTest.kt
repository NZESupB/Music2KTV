package com.music2ktv.engine.template

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TemplateCodecTest {
    @Test
    fun builtinsRoundTrip() {
        BuiltinTemplates.ALL.forEach { t ->
            assertEquals(t, TemplateCodec.decode(TemplateCodec.encode(t)))
        }
    }

    @Test
    fun unknownKeysIgnoredAndDefaultsApplied() {
        val t = TemplateCodec.decode("""{"id":"u1","name":"我的模板","future":123,"lyric":{"fontSizeSp":80}}""")
        assertEquals(80, t.lyric.fontSizeSp)
        assertEquals(BackgroundType.BLURRED_COVER, t.background.type)
        assertTrue(t.showNextSong)
    }

    @Test
    fun serialNamesAreStable() {
        val neonJson = TemplateCodec.encode(BuiltinTemplates.NEON)
        assertTrue(neonJson.contains("\"side_cover\""))
        assertTrue(neonJson.contains("\"ring\""))

        val centerJson = TemplateCodec.encode(BuiltinTemplates.CLASSIC.copy(lyric = LyricStyle(layout = LyricLayout.CENTER_SCROLL)))
        assertTrue(centerJson.contains("\"center_scroll\""))

        val classicJson = TemplateCodec.encode(BuiltinTemplates.CLASSIC.copy(lyric = LyricStyle(layout = LyricLayout.CLASSIC_TWO_LINE)))
        assertTrue(classicJson.contains("\"classic_two_line\""))
    }

    @Test
    fun legacyV1TemplatesAndOverridesStillDecode() {
        val v1Classic =
            """{"id":"builtin.classic","name":"经典 KTV","version":1,"builtin":true,"lyric":{"layout":"classic_two_line","fontSizeSp":72}}"""
        val decoded = TemplateCodec.decode(v1Classic)
        assertEquals(1, decoded.version)
        assertEquals(LyricLayout.CLASSIC_TWO_LINE, decoded.lyric.layout)
        assertEquals(72, decoded.lyric.fontSizeSp)

        val v1Partial = """{"id":"custom-v1","name":"旧自定义","version":1}"""
        val decodedPartial = TemplateCodec.decode(v1Partial)
        assertEquals(LyricLayout.CLASSIC_TWO_LINE, decodedPartial.lyric.layout)
    }

    @Test
    fun v2FeaturesRequireAndUpgradeToVersion2() {
        val v1SideCoverJson =
            """{"id":"legacy-1","name":"旧模板","version":1,"lyric":{"layout":"side_cover"}}"""
        val err = assertThrows(IllegalArgumentException::class.java) { TemplateCodec.decode(v1SideCoverJson) }
        assertTrue(err.message!!.contains("版本 2"))

        val legacyV1 =
            TemplateCodec.decode(
                """{"id":"legacy-1","name":"旧模板","version":1,"lyric":{"layout":"classic_two_line"}}""",
            )
        // 未启用 v2 特性时保持 v1
        assertEquals(1, legacyV1.withRequiredVersion().version)

        val editedToSideCover = legacyV1.copy(lyric = legacyV1.lyric.copy(layout = LyricLayout.SIDE_COVER))
        assertThrows(IllegalArgumentException::class.java) { TemplateCodec.encode(editedToSideCover) }

        val upgraded = editedToSideCover.withRequiredVersion()
        assertEquals(KtvTemplate.CURRENT_VERSION, upgraded.version)
        val exported = TemplateCodec.encode(upgraded)
        assertTrue(exported.contains("\"version\": 2"))
        assertTrue(exported.contains("\"side_cover\""))
        assertEquals(upgraded, TemplateCodec.decode(exported))
    }

    @Test
    fun spectrumLevelsZeroAllBandsWhenAnimationDisabled() {
        val raw = listOf(0.2f, 0.8f, 1.4f, -0.1f)
        assertEquals(listOf(0.2f, 0.8f, 1.0f, 0.0f), SpectrumLevels.effectiveLevels(raw, animate = true))
        assertEquals(listOf(0f, 0f, 0f, 0f), SpectrumLevels.effectiveLevels(raw, animate = false))
        assertEquals(0f, SpectrumLevels.effectiveEnergy(0.95f, animate = false), 0.0001f)
    }

    @Test
    fun lyricLayoutMetricsClampsFontSizeForShortLandscapeScreens() {
        val weights = listOf(0.62f, 1.0f, 0.62f)
        // TV 充裕高度保留请求的 72sp
        assertEquals(72f, LyricLayoutMetrics.fitFontSizeSp(72, 384f, weights, translationReserveDp = 24f), 0.1f)
        // 手机横屏紧凑高度自动收敛，总高度不超过可用区域
        val compactSp = LyricLayoutMetrics.fitFontSizeSp(72, 220f, weights, translationReserveDp = 24f)
        assertTrue(compactSp < 72f && compactSp >= 18f)
        val totalHeight = weights.sum() * compactSp * 1.35f + 16f + 24f
        assertTrue(totalHeight <= 220.5f)
    }

    @Test
    fun lyricLayoutPlanHandles160spLongTranslationFontScaleAndTinyViewport() {
        val candidates =
            listOf(
                LyricLineSlot(0, isCurrent = false, weight = 0.58f, hasTranslation = false),
                LyricLineSlot(1, isCurrent = true, weight = 1.0f, hasTranslation = true),
                LyricLineSlot(2, isCurrent = false, weight = 0.58f, hasTranslation = false),
            )

        fun fakeMeasureTranslation(
            fontScale: Float,
            chars: Int,
            maxWidthDp: Float,
        ): (Int, Float, Int) -> Float =
            { _, transSp, maxLines ->
                val charsPerLine = (maxWidthDp / (transSp * fontScale * 0.9f)).toInt().coerceAtLeast(6)
                val lines = ((chars + charsPerLine - 1) / charsPerLine).coerceIn(1, maxLines)
                lines * transSp * fontScale * 1.28f
            }

        fun totalUsedHeight(
            plan: LyricLayoutPlan,
            fontScale: Float,
            measure: (Int, Float, Int) -> Float,
        ): Float {
            val shown = candidates.filter { it.lineIndex in plan.visibleIndices }
            val lyricH = shown.sumOf { (plan.activeFontSizeSp * fontScale * 1.35f * it.weight).toDouble() }.toFloat()
            val gaps = (shown.size - 1).coerceAtLeast(0) * plan.lineSpacingDp
            val transH =
                if (plan.translationMaxLines == 0) {
                    0f
                } else {
                    shown
                        .filter { it.hasTranslation }
                        .sumOf {
                            measure(
                                it.lineIndex,
                                plan.translationFontSizeSp,
                                plan.translationMaxLines,
                            ).toDouble() + plan.lineSpacingDp
                        }.toFloat()
                }
            return lyricH + gaps + transH
        }

        // 1) 160sp + 长翻译（80 字）在窄列 320dp、高 180dp 内不溢出，且保留多行翻译
        val measureLong = fakeMeasureTranslation(fontScale = 1f, chars = 80, maxWidthDp = 320f)
        val plan160 =
            LyricLayoutMetrics.plan(
                requestedSp = 160,
                availableHeightDp = 180f,
                fontScale = 1f,
                candidates = candidates,
                measureTranslationDp = measureLong,
            )
        assertTrue(1 in plan160.visibleIndices)
        assertTrue(plan160.translationMaxLines >= 2)
        assertTrue(totalUsedHeight(plan160, 1f, measureLong) <= 180.5f)

        // 2) 系统字体放大 2.0x + 有限高度 120dp：优先保住当前行与翻译，总高度不溢出
        val measureScaled = fakeMeasureTranslation(fontScale = 2.0f, chars = 60, maxWidthDp = 360f)
        val planScaled =
            LyricLayoutMetrics.plan(
                requestedSp = 64,
                availableHeightDp = 120f,
                fontScale = 2.0f,
                candidates = candidates,
                measureTranslationDp = measureScaled,
            )
        assertTrue(1 in planScaled.visibleIndices)
        assertTrue(planScaled.translationMaxLines >= 1)
        assertTrue(totalUsedHeight(planScaled, 2.0f, measureScaled) <= 120.5f)

        // 3) 极小视口（64dp，低于原 96dp 下限）+ 字体放大 1.5x：不按 96dp 虚高排版，优先保当前行与翻译
        val measureTiny = fakeMeasureTranslation(fontScale = 1.5f, chars = 40, maxWidthDp = 300f)
        val planTiny =
            LyricLayoutMetrics.plan(
                requestedSp = 64,
                availableHeightDp = 64f,
                fontScale = 1.5f,
                candidates = candidates,
                measureTranslationDp = measureTiny,
            )
        assertEquals(listOf(1), planTiny.visibleIndices)
        assertTrue(planTiny.translationMaxLines >= 1)
        assertTrue(totalUsedHeight(planTiny, 1.5f, measureTiny) <= 64.5f)
    }

    @Test
    fun verticalInsetsSeparatesPreviewFromSingingAndReservesBottomHud() {
        // 低于 280dp 的手机演唱不得误用 14dp 预览基线
        val shortPhoneSinging =
            LyricLayoutMetrics.verticalInsets(
                isPreview = false,
                isTouch = true,
                isSideCover = true,
                songInfoPosition = SongInfoPosition.TOP,
                viewportHeightDp = 240f,
                safeTopDp = 8f,
                safeBottomDp = 20f,
                measuredTopHudDp = 64f,
                measuredBottomHudDp = 62f,
            )
        assertEquals(false, shortPhoneSinging.compactNotes)
        assertTrue(shortPhoneSinging.notesBaselineFromBottomDp >= 20f + 62f + 8f)
        assertTrue(shortPhoneSinging.bottomPadDp >= shortPhoneSinging.notesBaselineFromBottomDp + 42f)

        // 底部歌曲信息时，音符基线必须高于底部 HUD（歌曲信息 + 进度条），歌词底部留白再高于音符峰值
        val bottomInfoSinging =
            LyricLayoutMetrics.verticalInsets(
                isPreview = false,
                isTouch = true,
                isSideCover = true,
                songInfoPosition = SongInfoPosition.BOTTOM,
                viewportHeightDp = 411f,
                safeBottomDp = 20f,
                measuredBottomHudDp = 122f,
            )
        assertTrue(bottomInfoSinging.notesBaselineFromBottomDp >= 20f + 122f + 8f)
        assertTrue(bottomInfoSinging.bottomPadDp >= bottomInfoSinging.notesBaselineFromBottomDp + 42f)

        // 显式预览且高度 < 280dp 时才使用紧凑预览参数
        val compactPreview =
            LyricLayoutMetrics.verticalInsets(
                isPreview = true,
                isTouch = false,
                isSideCover = true,
                songInfoPosition = SongInfoPosition.TOP,
                viewportHeightDp = 240f,
            )
        assertEquals(true, compactPreview.compactNotes)
        assertEquals(14f, compactPreview.notesBaselineFromBottomDp, 0.1f)
    }

    @Test
    fun verticalInsetsReservesTopEndQrAcrossAllSongInfoPositionsOnTouch() {
        val safeTop = 8f
        val qrReserve = 94f

        // 触屏隐藏歌曲信息且右上角展示二维码时，顶部留白必须容纳二维码及其标签与间距
        val hiddenWithQr =
            LyricLayoutMetrics.verticalInsets(
                isPreview = false,
                isTouch = true,
                isSideCover = false,
                songInfoPosition = SongInfoPosition.HIDDEN,
                viewportHeightDp = 411f,
                safeTopDp = safeTop,
                measuredTopEndHudDp = qrReserve,
            )
        assertTrue(hiddenWithQr.topPadDp >= safeTop + qrReserve + 8f)

        // 触屏底部歌曲信息且右上角展示二维码时，同样不能进入二维码区域
        val bottomWithQr =
            LyricLayoutMetrics.verticalInsets(
                isPreview = false,
                isTouch = true,
                isSideCover = false,
                songInfoPosition = SongInfoPosition.BOTTOM,
                viewportHeightDp = 411f,
                safeTopDp = safeTop,
                measuredTopEndHudDp = qrReserve,
            )
        assertTrue(bottomWithQr.topPadDp >= safeTop + qrReserve + 8f)

        // 触屏顶部歌曲信息且无二维码占用时，保持原有留白
        val topWithoutQr =
            LyricLayoutMetrics.verticalInsets(
                isPreview = false,
                isTouch = true,
                isSideCover = false,
                songInfoPosition = SongInfoPosition.TOP,
                viewportHeightDp = 411f,
                safeTopDp = safeTop,
                measuredTopEndHudDp = 0f,
            )
        assertEquals(safeTop + 64f + 8f, topWithoutQr.topPadDp, 0.1f)

        // 触屏顶部歌曲信息且二维码高于歌曲信息行时，按二维码占用取更大值
        val topWithQr =
            LyricLayoutMetrics.verticalInsets(
                isPreview = false,
                isTouch = true,
                isSideCover = false,
                songInfoPosition = SongInfoPosition.TOP,
                viewportHeightDp = 411f,
                safeTopDp = safeTop,
                measuredTopHudDp = 64f,
                measuredTopEndHudDp = qrReserve,
            )
        assertTrue(topWithQr.topPadDp >= safeTop + qrReserve + 8f)

        // 预览分支不受右上二维码占用影响
        val previewIgnoringQr =
            LyricLayoutMetrics.verticalInsets(
                isPreview = true,
                isTouch = true,
                isSideCover = false,
                songInfoPosition = SongInfoPosition.HIDDEN,
                viewportHeightDp = 411f,
                measuredTopEndHudDp = qrReserve,
            )
        assertEquals(24f, previewIgnoringQr.topPadDp, 0.1f)
    }

    @Test
    fun invalidInputRejectedWithReadableMessage() {
        val badColor =
            assertThrows(
                IllegalArgumentException::class.java,
            ) { TemplateCodec.decode("""{"id":"a","name":"b","lyric":{"unsungColor":"red"}}""") }
        assertTrue(badColor.message!!.contains("颜色格式"))
        assertThrows(IllegalArgumentException::class.java) { TemplateCodec.decode("""{"id":"a","name":"b","lyric":{"fontSizeSp":9}}""") }
        assertThrows(IllegalArgumentException::class.java) { TemplateCodec.decode("""{"id":"","name":"b"}""") }
        assertThrows(IllegalArgumentException::class.java) { TemplateCodec.decode("not json") }
        assertThrows(IllegalArgumentException::class.java) { TemplateCodec.decode("""{"id":"a","name":"b","version":99}""") }
    }

    @Test
    fun parseColor() {
        assertEquals(0xFFFF4FD8, TemplateCodec.parseColor("#FF4FD8"))
        assertEquals(0x80112233, TemplateCodec.parseColor("#80112233"))
    }
}
