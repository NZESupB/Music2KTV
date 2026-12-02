package com.music2ktv.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class MainViewModelQueryTest {
    @Test
    fun normalizeQueryUppercasesFiltersAndTruncates() {
        assertEquals("CSWF", MainViewModel.normalizeQuery("cswf"))
        assertEquals("JAY Z1", MainViewModel.normalizeQuery("jay z!@#1"))
        assertEquals("ABCDEFGH", MainViewModel.normalizeQuery("abcdefghij"))
        assertEquals("AB12", MainViewModel.normalizeQuery("a测试b-1_2"))
    }

    @Test
    fun normalizeQueryWithSelectionHandlesMiddleInvalidInsertion() {
        // 在 "AB" 中间输入 "x!" 后原始文本为 "Ax!B"，光标在 3（紧接 '!' 后、'B' 前）
        val mapped = MainViewModel.normalizeQueryWithSelection("Ax!B", 3, 3)
        assertEquals("AXB", mapped.text)
        assertEquals(2, mapped.selectionStart)
        assertEquals(2, mapped.selectionEnd)
    }

    @Test
    fun normalizeQueryWithSelectionHandlesTrailingInvalidChars() {
        val mapped = MainViewModel.normalizeQueryWithSelection("ab!@#", 5, 5)
        assertEquals("AB", mapped.text)
        assertEquals(2, mapped.selectionStart)
        assertEquals(2, mapped.selectionEnd)
    }

    @Test
    fun normalizeQueryWithSelectionHandlesTruncation() {
        // 超长末尾输入：截断到 MAX_QUERY=8，光标停在末尾 8
        val atEnd = MainViewModel.normalizeQueryWithSelection("abcdefghij", 10, 10)
        assertEquals("ABCDEFGH", atEnd.text)
        assertEquals(8, atEnd.selectionStart)
        assertEquals(8, atEnd.selectionEnd)

        // 超长中间插入：前 4 字符合法且在截断范围内，光标保留在 4
        val inMiddle = MainViewModel.normalizeQueryWithSelection("abxycdefgh", 4, 4)
        assertEquals("ABXYCDEF", inMiddle.text)
        assertEquals(4, inMiddle.selectionStart)
        assertEquals(4, inMiddle.selectionEnd)
    }
}
