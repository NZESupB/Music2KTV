package com.music2ktv.engine.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AbiSelectorTest {
    private val arm64 =
        UpdateAsset(
            name = "Music2KTV-v0.4.0-arm64-v8a.apk",
            downloadUrl = "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-arm64-v8a.apk",
            sizeBytes = 6_500_000L,
        )
    private val armv7 =
        UpdateAsset(
            name = "Music2KTV-v0.4.0-armeabi-v7a.apk",
            downloadUrl = "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-armeabi-v7a.apk",
            sizeBytes = 6_400_000L,
        )
    private val checksumFile =
        UpdateAsset(
            name = "SHA256SUMS.txt",
            downloadUrl = "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/SHA256SUMS.txt",
            sizeBytes = 256L,
        )
    private val untrustedApk =
        UpdateAsset(
            name = "Music2KTV-v0.4.0-x86_64.apk",
            downloadUrl = "https://evil.example.com/Music2KTV-v0.4.0-x86_64.apk",
            sizeBytes = 6_400_000L,
        )

    @Test
    fun `prefers arm64-v8a on 64-bit device supporting both`() {
        val result = AbiSelector.select(listOf("arm64-v8a", "armeabi-v7a"), listOf(checksumFile, armv7, arm64))
        assertTrue(result is AbiMatchResult.Matched)
        val matched = result as AbiMatchResult.Matched
        assertEquals("arm64-v8a", matched.matchedAbi)
        assertEquals(arm64.name, matched.asset.name)
    }

    @Test
    fun `matches armeabi-v7a on 32-bit TV box`() {
        val result = AbiSelector.select(listOf("armeabi-v7a"), listOf(arm64, armv7))
        assertTrue(result is AbiMatchResult.Matched)
        assertEquals("armeabi-v7a", (result as AbiMatchResult.Matched).matchedAbi)
    }

    @Test
    fun `returns Unsupported for x86_64 emulator and rejects untrusted domain apk`() {
        val result = AbiSelector.select(listOf("x86_64"), listOf(arm64, armv7, untrustedApk))
        assertTrue(result is AbiMatchResult.Unsupported)
        val unsupported = result as AbiMatchResult.Unsupported
        assertEquals(listOf("x86_64"), unsupported.supportedAbis)
        assertEquals(listOf("arm64-v8a", "armeabi-v7a"), unsupported.availableAbis)
    }
}
