package com.music2ktv.engine.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateDecisionTest {
    private fun release(
        tag: String,
        prerelease: Boolean = false,
        draft: Boolean = false,
        hintedCode: Long? = null,
    ) = UpdateRelease(
        tagName = tag,
        version = AppVersion.parse(tag)!!,
        title = tag,
        body = "release $tag",
        prerelease = prerelease,
        draft = draft,
        hintedVersionCode = hintedCode,
        assets =
            listOf(
                UpdateAsset(
                    name = "Music2KTV-$tag-arm64-v8a.apk",
                    downloadUrl = "https://github.com/NZESupB/Music2KTV/releases/download/$tag/Music2KTV-$tag-arm64-v8a.apk",
                    sizeBytes = 6_500_000L,
                ),
            ),
    )

    @Test
    fun `ignores prereleases by default but allows rc to upgrade to stable`() {
        val releases = listOf(release("v0.4.0-rc1", prerelease = true), release("v0.3.0"))
        val fromStable =
            UpdateDecision.evaluate(
                releases = releases,
                currentVersion = AppVersion.parse("0.3.0")!!,
                currentVersionCode = 6L,
                supportedAbis = listOf("arm64-v8a"),
            )
        assertEquals(UpdateCheckResult.UpToDate, fromStable)

        val fromRc =
            UpdateDecision.evaluate(
                releases = releases,
                currentVersion = AppVersion.parse("0.3.0-rc2")!!,
                currentVersionCode = 5L,
                supportedAbis = listOf("arm64-v8a"),
            )
        assertTrue(fromRc is UpdateCheckResult.UpdateAvailable)
        assertEquals("v0.3.0", (fromRc as UpdateCheckResult.UpdateAvailable).release.tagName)
    }

    @Test
    fun `respects ignoredTag on silent check but shows update on manual check or newer tag`() {
        val v040 = release("v0.4.0")
        val silentIgnored =
            UpdateDecision.evaluate(
                releases = listOf(v040),
                currentVersion = AppVersion.parse("0.3.0")!!,
                currentVersionCode = 6L,
                supportedAbis = listOf("arm64-v8a"),
                ignoredTag = "v0.4.0",
                manualCheck = false,
            )
        assertTrue(silentIgnored is UpdateCheckResult.Ignored)

        val manualOverride =
            UpdateDecision.evaluate(
                releases = listOf(v040),
                currentVersion = AppVersion.parse("0.3.0")!!,
                currentVersionCode = 6L,
                supportedAbis = listOf("arm64-v8a"),
                ignoredTag = "v0.4.0",
                manualCheck = true,
            )
        assertTrue(manualOverride is UpdateCheckResult.UpdateAvailable)

        val newerTag =
            UpdateDecision.evaluate(
                releases = listOf(v040, release("v0.4.1")),
                currentVersion = AppVersion.parse("0.3.0")!!,
                currentVersionCode = 6L,
                supportedAbis = listOf("arm64-v8a"),
                ignoredTag = "v0.4.0",
                manualCheck = false,
            )
        assertTrue(newerTag is UpdateCheckResult.UpdateAvailable)
        assertEquals("v0.4.1", (newerTag as UpdateCheckResult.UpdateAvailable).release.tagName)
    }

    @Test
    fun `filters drafts and reports unsupported ABI explicitly`() {
        val result =
            UpdateDecision.evaluate(
                releases = listOf(release("v0.5.0", draft = true), release("v0.4.0")),
                currentVersion = AppVersion.parse("0.3.0")!!,
                currentVersionCode = 6L,
                supportedAbis = listOf("x86_64"),
            )
        assertTrue(result is UpdateCheckResult.UnsupportedAbi)
        assertEquals("v0.4.0", (result as UpdateCheckResult.UnsupportedAbi).release.tagName)
    }
}
