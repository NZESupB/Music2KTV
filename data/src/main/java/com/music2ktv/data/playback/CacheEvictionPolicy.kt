@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import com.music2ktv.engine.io.DiskCachePolicy
import java.io.IOException

internal class CacheEvictionPolicy(
    private val cache: () -> Cache,
    private val active: CacheActiveBinding,
    private val keyGates: KeyGates,
    private val maxBytes: () -> Long,
) : CacheEvictor {
    suspend fun clear(drainOwner: suspend () -> Unit): Long {
        val available = cache()
        val before = available.getCacheSpace()
        keyGates.beginMaintenance()
        try {
            drainOwner()
            repeat(MAX_CLEAR_PASSES) {
                val beforeKey = active.currentKey()
                for (victim in available.getKeys().toList()) {
                    deleteKeyIfPermitted(victim)
                }
                if (active.currentKey() == beforeKey) return (before - available.getCacheSpace()).coerceAtLeast(0L)
            }
        } finally {
            keyGates.endMaintenance()
        }
        return (before - available.getCacheSpace()).coerceAtLeast(0L)
    }

    fun evictExclusive(keys: Collection<String>): Boolean {
        var allDeleted = true
        for (key in keys) {
            if (!deleteKeyIfPermitted(key)) allDeleted = false
        }
        return allDeleted
    }

    private fun deleteKeyIfPermitted(key: String): Boolean =
        runReservedDeletion(key, READER_EXIT_TIMEOUT_MS, active::reserveDeletion) { it.removeResource(key) }

    private fun runReservedDeletion(
        key: String,
        awaitTimeoutMs: Long,
        reserve: (String) -> Boolean,
        action: (Cache) -> Unit,
    ): Boolean {
        if (!reserve(key)) return false
        var committed = false
        try {
            keyGates.quarantine(listOf(key))
            try {
                val shouldAbort = { active.isDeletionAborted(key) }
                if (!keyGates.awaitIdle(listOf(key), awaitTimeoutMs, shouldAbort) || shouldAbort()) return false
                if (active.commitDeletion(key)) {
                    action(cache())
                    committed = true
                }
            } finally {
                keyGates.releaseQuarantine(listOf(key))
            }
            return committed
        } finally {
            active.releaseDeletion(key)
        }
    }

    fun dropOverLimitActive(
        key: String,
        contentBytes: Long,
        limit: Long,
    ): Boolean {
        if (DiskCachePolicy.isCacheable(contentBytes, limit)) return false
        val removed =
            runReservedDeletion(key, READER_EXIT_TIMEOUT_MS, { candidate ->
                if (!active.reserveActiveDrop(candidate)) throw IOException("该曲缓存仍在清理中，未删除")
                true
            }) { it.removeResource(key) }
        if (!removed) throw IOException("该曲缓存仍在使用中，未删除")
        return true
    }

    fun trimToBudget(
        inFlightBytes: Long = 0L,
        excludeKey: String? = null,
        limitProvider: () -> Long = maxBytes,
    ): Boolean {
        val available = cache()
        val skippedKeys = HashSet<String>()
        repeat(MAX_BUDGET_ROUNDS) {
            val overflow = available.getCacheSpace() + inFlightBytes - limitProvider().coerceAtLeast(0L)
            if (overflow <= 0L) return true
            if (!removeSpansForOverflow(available, overflow, excludeKey, skippedKeys)) return false
        }
        return available.getCacheSpace() + inFlightBytes <= limitProvider().coerceAtLeast(0L)
    }

    private fun removeSpansForOverflow(
        available: Cache,
        overflowBytes: Long,
        excludeKey: String?,
        skippedKeys: MutableSet<String>,
    ): Boolean {
        while (true) {
            val spansById = LinkedHashMap<String, CacheSpan>()
            for (key in available.getKeys().toList()) {
                if (active.isActiveKey(key) || key == excludeKey || key in skippedKeys) continue
                for (span in available.getCachedSpans(key)) {
                    if (span.isCached) spansById["${span.key}@${span.position}"] = span
                }
            }
            if (spansById.isEmpty()) return false
            val entries = spansById.map { (id, span) -> DiskCachePolicy.Entry(id, span.length, span.lastTouchTimestamp) }
            val victims = DiskCachePolicy.planOverflow(overflowBytes, entries)
            if (victims.isEmpty()) return false
            val byKey = victims.mapNotNull { victim -> spansById[victim.key] }.groupBy { it.key }
            var freedAny = false
            var addedSkipped = false
            for ((key, spans) in byKey) {
                val before = available.getCacheSpace()
                val committed =
                    runReservedDeletion(key, EVICT_IDLE_TIMEOUT_MS, active::reserveDeletion) { removable ->
                        spans.forEach(removable::removeSpan)
                    }
                if (committed && available.getCacheSpace() < before) {
                    freedAny = true
                } else if (skippedKeys.add(key)) {
                    addedSkipped = true
                }
            }
            if (freedAny) return true
            if (!addedSkipped) return false
        }
    }

    override fun requiresCacheSpanTouches(): Boolean = true

    override fun onCacheInitialized() = Unit

    override fun onStartFile(
        cache: Cache,
        key: String,
        position: Long,
        length: Long,
    ) = Unit

    override fun onSpanAdded(
        cache: Cache,
        span: CacheSpan,
    ) = Unit

    override fun onSpanRemoved(
        cache: Cache,
        span: CacheSpan,
    ) = Unit

    override fun onSpanTouched(
        cache: Cache,
        oldSpan: CacheSpan,
        newSpan: CacheSpan,
    ) = Unit

    private companion object {
        const val READER_EXIT_TIMEOUT_MS = 5_000L
        const val EVICT_IDLE_TIMEOUT_MS = 500L
        const val MAX_BUDGET_ROUNDS = 8
        const val MAX_CLEAR_PASSES = 3
    }
}
