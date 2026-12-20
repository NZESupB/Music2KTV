package com.music2ktv.data.update

import com.music2ktv.engine.update.MirrorConfig
import com.music2ktv.engine.update.MirrorNode

object UpdateMirrorConfig {
    fun create(): MirrorConfig {
        val edgeOne = MirrorNode("edgeone-gh-proxy", "加速节点 1（EdgeOne）", "https://edgeone.gh-proxy.org/", true, false, true)
        val hongKong = MirrorNode("hk-gh-proxy", "加速节点 2（香港）", "https://hk.gh-proxy.org/", true, false, true)
        val backup = MirrorNode("v6-gh-proxy", "加速节点 3（备用集群）", "https://v6.gh-proxy.com/", true, false, true)
        val ghFast = MirrorNode("ghfast", "加速节点 4（GHFast）", "https://ghfast.top/", false, true, true)
        val main = MirrorNode("gh-proxy-main", "加速节点 5（主节点）", "https://gh-proxy.org/", true, false, true)
        val direct = MirrorNode("direct", "GitHub 直连", null, true, true, true)
        return MirrorConfig(
            repositoryOwner = "NZESupB",
            repositoryName = "Music2KTV",
            directNode = direct,
            apiPriorityNodes = listOf(edgeOne, hongKong, backup, main, direct),
            webFallbackNodes = listOf(ghFast, direct),
            downloadPriorityNodes = listOf(hongKong, edgeOne, ghFast, backup, main, direct),
            customNodeLabel = "自定义镜像",
        )
    }
}
