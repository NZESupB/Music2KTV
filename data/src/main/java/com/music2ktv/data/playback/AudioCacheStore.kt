@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.SimpleCache
import com.music2ktv.data.ports.AudioByteCache
import com.music2ktv.data.settings.SettingsStore
import com.music2ktv.engine.io.DiskCachePolicy
import java.io.File

internal const val FAST_START_FRAGMENT_BYTES = 64L * 1024L
internal const val FAST_START_WINDOW_BYTES = 1024L * 1024L
internal const val PREFETCH_FRAGMENT_BYTES = 256L * 1024L

internal sealed interface LimitOutcome {
    data object Applied : LimitOutcome

    data object MediaChanged : LimitOutcome

    data class Rejected(
        val reason: String,
    ) : LimitOutcome
}

open class AudioCacheStore(
    context: Context,
    private val preferences: SettingsStore,
) : AudioByteCache {
    private val appContext = context.applicationContext
    private val lock = Any()
    private val databaseProvider by lazy { StandaloneDatabaseProvider(appContext) }
    private var instance: SimpleCache? = null

    @Volatile
    private var ready = false

    internal val keyGates = KeyGates()
    private val ranges = CacheRangeStore(::simpleCache, { synchronized(lock) { instance } }, keyGates)
    private val active = CacheActiveBinding(ranges::notifyCommitSignal)
    private val eviction = CacheEvictionPolicy(::simpleCache, active, keyGates) { maxBytes }

    open val maxBytes: Long get() = DiskCachePolicy.normalizeMaxBytes(preferences.state.value.playbackCacheMaxBytes)

    fun setActive(
        key: String?,
        contentBytes: Long,
    ) = active.setActive(key, contentBytes)

    internal suspend fun publishActiveSuspended(
        key: String?,
        contentBytes: Long,
    ): Boolean = active.publishActiveSuspended(key, contentBytes)

    fun isActiveCacheable(): Boolean = active.isCacheable(maxBytes)

    override fun isActiveKey(key: String?): Boolean = active.isActiveKey(key)

    fun usedBytes(): Long = simpleCache().getCacheSpace()

    fun cachedBytes(
        key: String,
        contentBytes: Long,
    ): Long = if (contentBytes <= 0L) 0L else simpleCache().getCachedBytes(key, 0L, contentBytes)

    open fun isFullyCached(
        key: String,
        contentBytes: Long,
    ): Boolean = contentBytes > 0L && simpleCache().isCached(key, 0L, contentBytes)

    internal fun notifyCommitSignal() = ranges.notifyCommitSignal()

    override fun readCachedRange(
        key: String,
        offset: Long,
        length: Int,
    ): ByteArray? = ranges.readCachedRange(key, offset, length)

    override fun awaitCachedRange(
        key: String,
        offset: Long,
        length: Int,
        timeoutMs: Long,
    ): ByteArray? = ranges.awaitCachedRange(key, offset, length, timeoutMs, active::isActiveKey)

    fun spanCovering(
        key: String,
        position: Long,
    ): CacheSpan? = ranges.spanCovering(key, position)

    fun firstMissing(
        key: String,
        from: Long,
        end: Long,
    ): Long? = ranges.firstMissing(key, from, end)

    fun nextCachedSpanStart(
        key: String,
        from: Long,
    ): Long? = ranges.nextCachedSpanStart(key, from)

    internal fun rangeIndexOf(key: String): ByteRangeIndex = ByteRangeIndex { from, end -> firstMissing(key, from, end) }

    internal fun lockWriteRange(
        key: String,
        position: Long,
        length: Long,
    ): CacheSpan? = ranges.lockWriteRange(key, position, length)

    internal fun unlockWriteRange(span: CacheSpan) = simpleCache().releaseHoleSpan(span)

    internal suspend fun clear(drainOwner: suspend () -> Unit): Long = eviction.clear(drainOwner)

    fun evictExclusive(keys: Collection<String>): Boolean = eviction.evictExclusive(keys)

    fun dropOverLimitActive(
        key: String,
        contentBytes: Long,
        limit: Long,
    ): Boolean = eviction.dropOverLimitActive(key, contentBytes, limit)

    internal fun touchCachedSpan(
        key: String,
        position: Long,
    ) = ranges.touchCachedSpan(key, position)

    internal fun drainPendingEvictions(excludeKey: String? = null): Boolean = enforceWriteBudget(0L, excludeKey)

    internal fun enforceWriteBudget(
        inFlightBytes: Long,
        excludeKey: String?,
    ): Boolean = !ready || keyGates.isMaintenanceWindow() || eviction.trimToBudget(inFlightBytes.coerceAtLeast(0L), excludeKey)

    internal fun beginMaintenanceWindow() = keyGates.beginMaintenance()

    internal fun endMaintenanceWindow() = keyGates.endMaintenance()

    internal suspend fun reclaimWithinWindow(
        limit: Long,
        drainOwner: suspend () -> Unit,
        stillValid: () -> Boolean,
    ): LimitOutcome {
        val normalized = DiskCachePolicy.normalizeMaxBytes(limit)
        drainOwner()
        if (!stillValid()) return LimitOutcome.MediaChanged
        if (!eviction.trimToBudget(limitProvider = { normalized })) {
            return LimitOutcome.Rejected("缓存占用未能回收到新上限以内（${usedBytes()} > $normalized），上限未更改")
        }
        return LimitOutcome.Applied
    }

    internal fun commitMaxBytes(limit: Long) = preferences.playbackCacheMaxBytes(DiskCachePolicy.normalizeMaxBytes(limit))

    internal fun playbackDataSourceFactory(
        session: PlaybackSession?,
        demand: PlaybackDemand,
        contentBytes: Long,
        directOnly: Boolean = false,
        readerWaitTimeoutMs: Long = CACHE_READER_WAIT_TIMEOUT_MS,
        background: Boolean = false,
        upstreamForLease: (SourceCancellation) -> DataSource.Factory,
    ): DataSource.Factory =
        DataSource.Factory {
            if (directOnly) {
                SessionDirectDataSource(session, upstreamForLease)
            } else {
                CacheReadDataSource(this, session, demand, contentBytes, readerWaitTimeoutMs, background)
            }
        }

    fun writeDataSourceFactory(
        upstream: DataSource.Factory,
        fastStartLimitBytes: Long = FAST_START_WINDOW_BYTES,
        onFragmentCommitted: (() -> Unit)? = null,
    ): DataSource.Factory =
        DataSource.Factory {
            CacheWriteDataSource(upstream.createDataSource(), simpleCache(), fastStartLimitBytes) {
                notifyCommitSignal()
                onFragmentCommitted?.invoke()
            }
        }

    open fun createPrefetchDataSource(upstream: DataSource.Factory): DataSource =
        createPrefetchDataSource(upstream, FAST_START_WINDOW_BYTES, null)

    internal open fun createPrefetchDataSource(
        upstream: DataSource.Factory,
        fastStartLimitBytes: Long,
        onFragmentCommitted: (() -> Unit)?,
    ): DataSource = writeDataSourceFactory(upstream, fastStartLimitBytes, onFragmentCommitted).createDataSource()

    fun simpleCache(): SimpleCache =
        synchronized(lock) {
            instance ?: SimpleCache(File(appContext.cacheDir, "playback"), eviction, databaseProvider).also { cache ->
                instance = cache
                ready = true
                eviction.trimToBudget(limitProvider = { maxBytes })
            }
        }

    fun prepare() {
        simpleCache()
    }
}
