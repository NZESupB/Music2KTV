package com.music2ktv.data.update

import com.music2ktv.engine.update.MirrorMode
import com.music2ktv.engine.update.MirrorNode
import com.music2ktv.engine.update.RequestPurpose
import java.util.concurrent.ConcurrentHashMap

internal class MirrorFailoverScheduler(
    private val clockMs: () -> Long,
    private val nodesProvider: (RequestPurpose, MirrorMode, String?, String?, Set<String>) -> List<MirrorNode>,
) {
    @Volatile
    private var stickyApiNodeId: String? = null

    @Volatile
    private var stickyDownloadNodeId: String? = null

    private val cooldownUntilMs = ConcurrentHashMap<String, Long>()

    fun candidates(
        purpose: RequestPurpose,
        mode: MirrorMode,
        customMirrorPrefix: String?,
        excludedNodeIds: Set<String> = emptySet(),
    ): List<MirrorNode> {
        val stickyId =
            when (purpose) {
                RequestPurpose.API_METADATA -> stickyApiNodeId
                RequestPurpose.APK_DOWNLOAD -> stickyDownloadNodeId
                RequestPurpose.WEB_FALLBACK -> null
            }
        return nodesProvider(purpose, mode, customMirrorPrefix, stickyId, activeCooldowns())
            .filter { it.id !in excludedNodeIds }
    }

    fun recordSuccess(
        node: MirrorNode,
        purpose: RequestPurpose,
    ) {
        cooldownUntilMs.remove(node.id)
        when (purpose) {
            RequestPurpose.API_METADATA -> stickyApiNodeId = node.id
            RequestPurpose.APK_DOWNLOAD -> stickyDownloadNodeId = node.id
            RequestPurpose.WEB_FALLBACK -> Unit
        }
    }

    fun recordFailure(node: MirrorNode) {
        cooldownUntilMs[node.id] = clockMs() + NODE_COOLDOWN_MS
        if (stickyApiNodeId == node.id) stickyApiNodeId = null
        if (stickyDownloadNodeId == node.id) stickyDownloadNodeId = null
    }

    private fun activeCooldowns(): Set<String> {
        val now = clockMs()
        val cooled = HashSet<String>()
        val iterator = cooldownUntilMs.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (entry.value > now) cooled += entry.key else iterator.remove()
        }
        return cooled
    }

    companion object {
        private const val NODE_COOLDOWN_MS = 10L * 60L * 1000L
    }
}
