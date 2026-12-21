package com.music2ktv.engine.ktv

import com.music2ktv.engine.lyrics.LyricLine
import com.music2ktv.engine.lyrics.LyricWord
import com.music2ktv.engine.lyrics.Lyrics
import java.text.BreakIterator

data class BoundedLyricLine(
    val line: LyricLine,
    val clipped: Boolean,
)

data class BoundedPlainLyrics(
    val lines: List<LyricLine>,
    val truncated: Boolean,
    val totalInputLines: Int,
)

data class BoundedSyncedWindow(
    val indices: List<Int>,
    val visibleLines: Map<Int, LyricLine>,
    val truncated: Boolean,
)

/** 限制展示输入规模，避免异常长文本造成全量排版；不修改存储原文。 */
object LyricDisplayBudget {
    const val MAX_LINE_DISPLAY_CHARS = 2_000
    const val MAX_WORDS_PER_LINE = 1_000
    const val MAX_TRANSLATION_DISPLAY_CHARS = 500
    const val MAX_SYNCED_LINES = 2_000
    const val MAX_PLAIN_LINES = 200
    const val MAX_PLAIN_TOTAL_CHARS = 12_000
    const val MAX_PLAIN_PAGES = 600

    private const val UNICODE_LOOKBACK_CHARS = 32
    private const val UNICODE_LOOKAHEAD_CHARS = 16

    fun safeTextCut(
        text: String,
        maxChars: Int,
    ): Int {
        if (maxChars <= 0 || text.isEmpty()) return 0
        if (text.length <= maxChars) return text.length
        val windowStart = (maxChars - UNICODE_LOOKBACK_CHARS).coerceAtLeast(0)
        val windowEnd = (maxChars + UNICODE_LOOKAHEAD_CHARS).coerceAtMost(text.length)
        val slice = text.substring(windowStart, windowEnd)
        val localTarget = maxChars - windowStart
        val iterator = BreakIterator.getCharacterInstance()
        iterator.setText(slice)
        val cut =
            if (iterator.isBoundary(localTarget)) {
                maxChars
            } else {
                val previous = iterator.preceding(localTarget)
                if (previous > 0) windowStart + previous else surrogateSafeCut(text, maxChars)
            }
        return surrogateSafeCut(text, cut)
    }

    private fun surrogateSafeCut(
        text: String,
        limit: Int,
    ): Int {
        var end = limit.coerceIn(0, text.length)
        if (end > 0 && end < text.length && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) {
            end -= 1
        }
        return end
    }

    fun limitLine(
        line: LyricLine,
        maxChars: Int = MAX_LINE_DISPLAY_CHARS,
        maxWords: Int = MAX_WORDS_PER_LINE,
        maxTranslationChars: Int = MAX_TRANSLATION_DISPLAY_CHARS,
        keepWords: Boolean = true,
    ): BoundedLyricLine {
        val rawTrans = line.translation
        val transClipped = rawTrans != null && rawTrans.length > maxTranslationChars
        val safeTrans =
            if (transClipped) {
                rawTrans.substring(0, safeTextCut(rawTrans, maxTranslationChars))
            } else {
                rawTrans
            }
        if (!keepWords || line.words.isEmpty()) {
            val textClipped = line.text.length > maxChars
            val safeText =
                if (textClipped) {
                    line.text.substring(0, safeTextCut(line.text, maxChars))
                } else {
                    line.text
                }
            val clearedWords = !keepWords && line.words.isNotEmpty()
            val output =
                if (!textClipped && !transClipped && !clearedWords) {
                    line
                } else {
                    line.copy(text = safeText, words = if (keepWords) line.words else emptyList(), translation = safeTrans)
                }
            return BoundedLyricLine(output, clipped = textClipped || transClipped)
        }
        val keptWords = ArrayList<LyricWord>(minOf(line.words.size, maxWords))
        var accumulatedChars = 0
        var textClipped = false
        for (word in line.words) {
            if (keptWords.size >= maxWords) {
                textClipped = true
                break
            }
            val remaining = maxChars - accumulatedChars
            if (remaining <= 0) {
                textClipped = true
                break
            }
            if (word.text.length <= remaining) {
                keptWords += word
                accumulatedChars += word.text.length
            } else {
                val cut = safeTextCut(word.text, remaining)
                if (cut > 0) {
                    val span = (word.endMs - word.startMs).coerceAtLeast(0L)
                    val partEnd = word.startMs + (span * cut) / word.text.length
                    keptWords += word.copy(endMs = partEnd, text = word.text.substring(0, cut))
                    accumulatedChars += cut
                }
                textClipped = true
                break
            }
        }
        val joined =
            if (!textClipped && accumulatedChars == line.text.length) line.text else keptWords.joinToString("") { it.text }
        val finalText =
            if (joined.length <= maxChars) {
                joined
            } else {
                textClipped = true
                joined.substring(0, safeTextCut(joined, maxChars))
            }
        val finalEndMs =
            if (!textClipped) {
                line.endMs
            } else {
                keptWords.lastOrNull()?.endMs?.coerceAtLeast(line.startMs) ?: line.endMs
            }
        val output =
            if (!textClipped && !transClipped) {
                line
            } else {
                line.copy(endMs = finalEndMs, text = finalText, words = keptWords, translation = safeTrans)
            }
        return BoundedLyricLine(output, clipped = textClipped || transClipped)
    }

    fun preparePlain(lyrics: Lyrics): BoundedPlainLyrics {
        if (lyrics.lines.isEmpty()) return BoundedPlainLyrics(emptyList(), truncated = false, totalInputLines = 0)
        val lineLimit = minOf(lyrics.lines.size, MAX_PLAIN_LINES)
        val output = ArrayList<LyricLine>(minOf(lineLimit, 64))
        var totalChars = 0
        var truncated = lyrics.lines.size > MAX_PLAIN_LINES
        for (index in 0 until lineLimit) {
            val remaining = MAX_PLAIN_TOTAL_CHARS - totalChars
            if (remaining <= 0) {
                truncated = true
                break
            }
            val bounded =
                limitLine(
                    line = lyrics.lines[index],
                    maxChars = minOf(MAX_LINE_DISPLAY_CHARS, remaining),
                    maxWords = 0,
                    maxTranslationChars = MAX_TRANSLATION_DISPLAY_CHARS,
                    keepWords = false,
                )
            if (bounded.clipped) truncated = true
            output += bounded.line
            totalChars += bounded.line.text.length
        }
        return BoundedPlainLyrics(output, truncated, lyrics.lines.size)
    }

    fun syncedIndexAt(
        lyrics: Lyrics,
        positionMs: Long,
    ): Int = lyrics.indexAt(positionMs, MAX_SYNCED_LINES)

    fun prepareSyncedWindow(
        lyrics: Lyrics,
        currentIndex: Int,
    ): BoundedSyncedWindow {
        if (lyrics.lines.isEmpty()) return BoundedSyncedWindow(emptyList(), emptyMap(), truncated = false)
        val lineCapExceeded = lyrics.lines.size > MAX_SYNCED_LINES
        val searchableCount = minOf(lyrics.lines.size, MAX_SYNCED_LINES)
        val clampedCurrent = currentIndex.coerceIn(0, searchableCount - 1)
        val indices =
            listOf(clampedCurrent - 1, clampedCurrent, clampedCurrent + 1, clampedCurrent + 2)
                .filter { it in 0 until searchableCount }
        val visible = HashMap<Int, LyricLine>(indices.size)
        var clippedAny = false
        for (index in indices) {
            val bounded = limitLine(lyrics.lines[index])
            if (bounded.clipped) clippedAny = true
            visible[index] = bounded.line
        }
        return BoundedSyncedWindow(indices, visible, truncated = lineCapExceeded || clippedAny)
    }
}
