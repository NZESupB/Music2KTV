package com.music2ktv.engine.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirrorUrlRewriterTest {
    @Test
    fun `validates official URL whitelist and blocks attacks`() {
        assertTrue(MirrorUrlRewriter.isAllowedOfficialUrl(MirrorUrlRewriter.API_RELEASES_URL))
        assertTrue(
            MirrorUrlRewriter.isAllowedOfficialUrl(
                "https://github.com/NZESupB/Music2KTV/releases/download/v0.3.0/Music2KTV-v0.3.0-arm64-v8a.apk",
            ),
        )
        assertFalse(MirrorUrlRewriter.isAllowedOfficialUrl("http://github.com/NZESupB/Music2KTV/releases/latest"))
        assertFalse(MirrorUrlRewriter.isAllowedOfficialUrl("https://github.com/Other/Repo/releases/latest"))
        assertFalse(MirrorUrlRewriter.isAllowedOfficialUrl("https://user@github.com/NZESupB/Music2KTV/releases/latest"))
        assertFalse(MirrorUrlRewriter.isAllowedOfficialUrl("https://github.com/NZESupB/Music2KTV/releases/../evil"))
        assertFalse(
            MirrorUrlRewriter.isAllowedOfficialUrl(
                "https://objects.githubusercontent.com/some/blob",
                allowAssetRedirectHosts = false,
            ),
        )
        assertTrue(
            MirrorUrlRewriter.isAllowedOfficialUrl(
                "https://objects.githubusercontent.com/some/blob",
                allowAssetRedirectHosts = true,
            ),
        )
    }

    @Test
    fun `normalizes custom HTTPS mirror prefix and rejects invalid inputs`() {
        assertEquals("https://mirror.example.com/", MirrorUrlRewriter.normalizeCustomMirrorPrefix("https://mirror.example.com"))
        assertEquals(
            "https://mirror.example.com/gh/",
            MirrorUrlRewriter.normalizeCustomMirrorPrefix("  HTTPS://Mirror.Example.com/gh  "),
        )
        assertNull(MirrorUrlRewriter.normalizeCustomMirrorPrefix("http://mirror.example.com/"))
        assertNull(MirrorUrlRewriter.normalizeCustomMirrorPrefix("https://user:pass@mirror.example.com/"))
        assertNull(MirrorUrlRewriter.normalizeCustomMirrorPrefix("https://mirror.example.com/?token=1"))
        assertNull(MirrorUrlRewriter.normalizeCustomMirrorPrefix("https://mirror.example.com/#frag"))
        assertNull(MirrorUrlRewriter.normalizeCustomMirrorPrefix("https://mirror.example.com/../etc"))
    }

    @Test
    fun `rewrites official url and prioritizes sticky and healthy nodes`() {
        val rewritten = MirrorUrlRewriter.rewrite(MirrorUrlRewriter.API_RELEASES_URL, MirrorCatalog.HK_GH_PROXY)
        assertEquals("https://hk.gh-proxy.org/${MirrorUrlRewriter.API_RELEASES_URL}", rewritten)
        assertNull(MirrorUrlRewriter.rewrite("https://evil.com/a.apk", MirrorCatalog.HK_GH_PROXY))

        val autoApi =
            MirrorUrlRewriter.candidateNodes(
                purpose = RequestPurpose.API_METADATA,
                mode = MirrorMode.AUTO,
                stickyNodeId = MirrorCatalog.V6_GH_PROXY.id,
                cooledDownNodeIds = setOf(MirrorCatalog.EDGEONE.id),
            )
        assertEquals(MirrorCatalog.V6_GH_PROXY.id, autoApi.first().id)
        assertEquals(MirrorCatalog.EDGEONE.id, autoApi.last().id)
        assertFalse(autoApi.any { it.id == MirrorCatalog.GHFAST.id })

        val directOnly = MirrorUrlRewriter.candidateNodes(RequestPurpose.APK_DOWNLOAD, MirrorMode.DIRECT_ONLY)
        assertEquals(listOf(MirrorCatalog.DIRECT), directOnly)

        val customNodes =
            MirrorUrlRewriter.candidateNodes(
                purpose = RequestPurpose.APK_DOWNLOAD,
                mode = MirrorMode.CUSTOM,
                customMirrorPrefix = "https://my-proxy.example.com",
            )
        assertEquals(MirrorCatalog.CUSTOM_NODE_ID, customNodes.first().id)
        assertEquals("https://my-proxy.example.com/", customNodes.first().prefix)
    }

    @Test
    fun `allows redirects to official CDN or same mirror origin and blocks http downgrade`() {
        assertTrue(
            MirrorUrlRewriter.isAllowedRedirectUrl(
                "https://release-assets.githubusercontent.com/github-production-release-asset/123",
                MirrorCatalog.HK_GH_PROXY,
            ),
        )
        assertTrue(
            MirrorUrlRewriter.isAllowedRedirectUrl(
                "https://hk.gh-proxy.org/cdn/file.apk",
                MirrorCatalog.HK_GH_PROXY,
            ),
        )
        assertFalse(
            MirrorUrlRewriter.isAllowedRedirectUrl(
                "http://hk.gh-proxy.org/cdn/file.apk",
                MirrorCatalog.HK_GH_PROXY,
            ),
        )
        assertFalse(
            MirrorUrlRewriter.isAllowedRedirectUrl(
                "https://unknown-third-party.example.net/file.apk",
                MirrorCatalog.HK_GH_PROXY,
            ),
        )
    }
}
