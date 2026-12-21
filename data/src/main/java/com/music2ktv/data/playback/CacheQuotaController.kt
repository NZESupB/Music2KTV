@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import com.music2ktv.engine.io.DiskCachePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

internal class CacheQuotaController(
    private val cache: PlaybackCache,
    private val tracks: PlaybackTrackLoader,
    private val host: ExoPlayerHost,
    private val readerCloseTimeoutMs: Long,
) {
    private val maintenanceMutex = Mutex()

    suspend fun evictCache(
        keys: Collection<String>,
        session: PlaybackSession?,
    ) {
        if (keys.isEmpty()) return
        val affectsCurrent = tracks.affectsCurrent(keys)
        if (affectsCurrent) tracks.suspendSeparation()
        try {
            tracks.separation.evict(keys)
            if (session != null) {
                session.retire()
                if (!session.awaitAllClosed(readerCloseTimeoutMs)) throw IOException("旧缓存读取尚未退出，无法安全清理该数据源缓存")
            }
            withContext(Dispatchers.IO) {
                cache.beginMaintenanceWindow()
                try {
                    tracks.prefetcher.cancelKeysAndWait(keys)
                    if (!cache.evictExclusive(keys)) throw IOException("旧缓存仍在使用中，未删除该数据源缓存")
                } finally {
                    cache.endMaintenanceWindow()
                }
            }
        } finally {
            if (affectsCurrent) tracks.resumeSeparation()
        }
    }

    suspend fun setCacheMaxBytes(bytes: Long): CacheLimitOutcome =
        withMaintenanceLock {
            try {
                applyCacheLimitLocked(DiskCachePolicy.normalizeMaxBytes(bytes))
            } catch (exception: CancellationException) {
                throw exception
            } catch (exception: IOException) {
                CacheLimitOutcome.Rejected(exception.message ?: "缓存上限未落实，请稍后重试")
            } catch (exception: RuntimeException) {
                CacheLimitOutcome.Rejected(exception.message ?: "缓存上限未落实（${exception.javaClass.simpleName}）")
            }
        }

    suspend fun clearCache(): Long =
        withMaintenanceLock {
            withContext(Dispatchers.IO) {
                val vocalFreed = tracks.separation.clear()
                vocalFreed + cache.clear(drainOwner = { tracks.prefetcher.cancelAllAndWait(keepPending = false) })
            }
        }

    private suspend fun <T> withMaintenanceLock(action: suspend () -> T): T =
        withContext(Dispatchers.Main) {
            maintenanceMutex.withLock {
                tracks.suspendSeparation()
                try {
                    action()
                } finally {
                    convergeAfterStoppedOwner()
                    tracks.resumeSeparation()
                }
            }
        }

    private suspend fun convergeAfterStoppedOwner() =
        withContext(NonCancellable) {
            if (tracks.loading?.isActive != true) tracks.ensurePrefetch()
        }

    private suspend fun applyCacheLimitLocked(normalized: Long): CacheLimitOutcome {
        repeat(MAX_MAINTENANCE_ATTEMPTS) {
            val epoch = tracks.mediaEpoch
            val binding = tracks.currentBinding(epoch)
            val player = host.instance
            val activeMedia = player != null && player.mediaItemCount > 0 && binding != null
            val overLimit = binding?.cacheKey != null && !DiskCachePolicy.isCacheable(binding.contentBytes, normalized)
            if (!overLimit || !activeMedia) {
                val applied = applyCacheableLimit(normalized, epoch)
                if (applied != null) return applied
            } else {
                val applied = applyOverLimit(normalized, requireNotNull(binding), epoch)
                if (applied != null) return applied
            }
        }
        return CacheLimitOutcome.Rejected("媒体在缩限过程中持续切换，上限未落实；请重试")
    }

    private suspend fun applyCacheableLimit(
        normalized: Long,
        epoch: Long,
    ): CacheLimitOutcome? {
        val position = host.instance?.currentPosition?.coerceAtLeast(0) ?: 0L
        val playWhenReady = host.instance?.playWhenReady ?: false
        var switchFailure: String? = null
        var modeSwitched = false
        cache.beginMaintenanceWindow()
        try {
            val applied =
                withContext(Dispatchers.IO) {
                    cache.reclaimWithinWindow(
                        limit = normalized,
                        drainOwner = { tracks.prefetcher.cancelAllAndWait(keepPending = false) },
                        stillValid = { tracks.mediaEpoch == epoch },
                    )
                }
            when (applied) {
                LimitOutcome.MediaChanged -> return null
                is LimitOutcome.Rejected -> return CacheLimitOutcome.Rejected(applied.reason)
                LimitOutcome.Applied -> Unit
            }
            if (tracks.mediaEpoch != epoch) return null
            val latest = tracks.currentBinding(epoch)
            if (latest != null &&
                latest.mode == DataSourceMode.Direct &&
                latest.cacheKey != null &&
                DiskCachePolicy.isCacheable(latest.contentBytes, normalized)
            ) {
                when (val switched = tracks.switchToCached(latest, position, playWhenReady, epoch)) {
                    ModeSwitchOutcome.Switched -> modeSwitched = true
                    ModeSwitchOutcome.MediaChanged -> return null
                    is ModeSwitchOutcome.Failed -> switchFailure = switched.reason
                }
            }
            if (switchFailure == null) {
                if (tracks.mediaEpoch != epoch && !modeSwitched) return null
                val finalBinding = tracks.currentBinding(tracks.mediaEpoch)
                val stillCacheable =
                    finalBinding == null ||
                        finalBinding.cacheKey == null ||
                        DiskCachePolicy.isCacheable(finalBinding.contentBytes, normalized)
                if (!stillCacheable) return null
                cache.commitMaxBytes(normalized)
            }
        } finally {
            cache.endMaintenanceWindow()
        }
        if (switchFailure != null) return CacheLimitOutcome.Rejected(switchFailure)
        tracks.ensurePrefetch()
        return CacheLimitOutcome.Applied(false)
    }

    private suspend fun applyOverLimit(
        normalized: Long,
        binding: MediaBinding,
        epoch: Long,
    ): CacheLimitOutcome? {
        val player = host.instance ?: return null
        val key = binding.cacheKey ?: return null
        val position = player.currentPosition.coerceAtLeast(0)
        val resumePlay = player.playWhenReady
        val session = tracks.currentSession
        var closed = true
        var failure: String? = null
        var handledExit = false
        cache.beginMaintenanceWindow()
        try {
            player.stop()
            session?.retire()
            val applied =
                withContext(Dispatchers.IO) {
                    cache.reclaimWithinWindow(
                        limit = normalized,
                        drainOwner = {
                            if (session != null) closed = session.awaitAllClosed(readerCloseTimeoutMs)
                            tracks.prefetcher.cancelAllAndWait(keepPending = false)
                            if (closed && tracks.mediaEpoch == epoch) cache.dropOverLimitActive(key, binding.contentBytes, normalized)
                        },
                        stillValid = { tracks.mediaEpoch == epoch },
                    )
                }
            when (applied) {
                LimitOutcome.MediaChanged -> {
                    handledExit = true
                    return null
                }
                is LimitOutcome.Rejected -> failure = applied.reason
                LimitOutcome.Applied -> if (!closed) failure = "当前曲缓存读取尚未退出，未更改上限；请稍后重试"
            }
            if (failure == null) {
                if (tracks.mediaEpoch != epoch) {
                    handledExit = true
                    return null
                }
                cache.commitMaxBytes(normalized)
            }
            handledExit = true
        } catch (exception: IOException) {
            if (tracks.mediaEpoch != epoch) {
                handledExit = true
                return null
            }
            failure = exception.message ?: "缓存上限未落实，请稍后重试"
            handledExit = true
        } catch (exception: CancellationException) {
            throw exception
        } catch (exception: RuntimeException) {
            if (tracks.mediaEpoch != epoch) {
                handledExit = true
                return null
            }
            failure = exception.message ?: "缓存上限未落实，请稍后重试"
            handledExit = true
        } finally {
            cache.endMaintenanceWindow()
            if (!handledExit && tracks.mediaEpoch == epoch) {
                withContext(NonCancellable) { tracks.restoreMedia(binding, position, resumePlay) }
            }
        }
        if (failure != null) {
            if (tracks.mediaEpoch == epoch) tracks.restoreMedia(binding, position, resumePlay)
            return CacheLimitOutcome.Rejected(failure)
        }
        tracks.restoreMedia(binding.copy(mode = DataSourceMode.Direct), position, resumePlay)
        return CacheLimitOutcome.Applied(true)
    }
}
