package com.music2ktv.engine.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubReleaseParserTest {
    private val shaArm64 = "41be8ec53235f56d09fa99b82a3b913482a490e45f1ee9bae0dea3812912ee1c"
    private val shaArmv7 = "776ba8b9e1b5a0b926f2d2d5d2f79d3fdefb671433c68bc676c30af70e212f91"

    @Test
    fun `parses real Music2KTV GitHub API releases payload with sha256 digest`() {
        val payload =
            """
            [
              {
                "tag_name": "v0.4.0",
                "name": "v0.4.0 缓冲提速与自动更新",
                "draft": false,
                "prerelease": false,
                "html_url": "https://github.com/NZESupB/Music2KTV/releases/tag/v0.4.0",
                "published_at": "2026-12-10T08:00:00Z",
                "body": "新增自动更新\nversionCode: 7",
                "assets": [
                  {
                    "name": "Music2KTV-v0.4.0-arm64-v8a.apk",
                    "size": 6508535,
                    "digest": "sha256:$shaArm64",
                    "browser_download_url": "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-arm64-v8a.apk"
                  },
                  {
                    "name": "Music2KTV-v0.4.0-armeabi-v7a.apk",
                    "size": 6406927,
                    "digest": "sha256:$shaArmv7",
                    "browser_download_url": "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-armeabi-v7a.apk"
                  },
                  {
                    "name": "evil-arm64-v8a.apk",
                    "size": 1234,
                    "browser_download_url": "https://github.com/OtherUser/OtherRepo/releases/download/v0.4.0/evil-arm64-v8a.apk"
                  }
                ]
              },
              {
                "tag_name": "v0.4.0-rc1",
                "name": "RC1",
                "draft": false,
                "prerelease": true,
                "body": null,
                "assets": []
              }
            ]
            """.trimIndent()

        val releases = GitHubReleaseParser.parseApiReleases(payload)
        assertEquals(2, releases.size)
        val stable = releases[0]
        assertEquals("v0.4.0", stable.tagName)
        assertEquals(AppVersion(0, 4, 0), stable.version)
        assertEquals(7L, stable.hintedVersionCode)
        assertFalse(stable.prerelease)
        // Evil third-party repo asset must be filtered out
        assertEquals(2, stable.assets.size)
        assertEquals(shaArm64, stable.assets[0].sha256)
        assertEquals("arm64-v8a", stable.assets[0].abi)
        assertEquals(shaArmv7, stable.assets[1].sha256)
        assertEquals("armeabi-v7a", stable.assets[1].abi)
        assertTrue(releases[1].prerelease)
        assertNull(releases[1].hintedVersionCode)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects fake 200 HTML landing page on API parser`() {
        GitHubReleaseParser.parseApiReleases("<!DOCTYPE html><html><body>gh-proxy home</body></html>")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects rate-limit JSON object instead of array`() {
        GitHubReleaseParser.parseApiReleases("""{"message":"API rate limit exceeded"}""")
    }

    @Test
    fun `parses web latest json and expanded_assets html with per-asset sha256`() {
        val latestTag = GitHubReleaseParser.parseWebLatestTag("""{"id":1,"tag_name":"v0.4.0"}""")
        assertEquals("v0.4.0", latestTag)

        val expandedHtml =
            """
            <ul>
              <li>
                <a href="/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-arm64-v8a.apk">arm64</a>
                <span>sha256:$shaArm64</span>
              </li>
              <li>
                <a href="/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-armeabi-v7a.apk">armv7</a>
                <span>sha256:$shaArmv7</span>
              </li>
            </ul>
            """.trimIndent()
        val release = GitHubReleaseParser.parseExpandedAssetsHtml("v0.4.0", expandedHtml)
        assertEquals(2, release.assets.size)
        assertEquals(shaArm64, release.assets[0].sha256)
        assertEquals(shaArmv7, release.assets[1].sha256)
        assertEquals(
            "https://github.com/NZESupB/Music2KTV/releases/download/v0.4.0/Music2KTV-v0.4.0-arm64-v8a.apk",
            release.assets[0].downloadUrl,
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects fake 200 HTML on web latest parser`() {
        GitHubReleaseParser.parseWebLatestTag("<html><body>proxy page</body></html>")
    }
}
