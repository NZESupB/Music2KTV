package com.music2ktv.data.playback

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class PrefetchScheduler(
    private val execute: suspend (PrefetchRequest, SourceCancellation, () -> Boolean) -> Unit,
) {
    private val lock = Any()
    private var scope: CoroutineScope? = null
    private var active: PrefetchRequest? = null
    private var activeJob: Job? = null
    private var activeCancellation: SourceCancellation? = null
    private var pending: PrefetchRequest? = null
    private var stopAll = false
    private var draining = false

    val runningKey: String?
        get() = synchronized(lock) { if (activeJob?.isActive == true) active?.key else null }

    fun isRunning(
        key: String,
        demand: PlaybackDemand?,
    ): Boolean =
        synchronized(lock) {
            val current = active
            activeJob?.isActive == true &&
                current?.key == key &&
                (demand == null || current.demand === demand) &&
                !current.cancelled &&
                !current.demand.isFinished() &&
                !stopAll
        }

    fun start(
        scope: CoroutineScope,
        request: PrefetchRequest,
    ): CompletableDeferred<Unit> {
        var cancellation: SourceCancellation? = null
        val superseded: PrefetchRequest?
        synchronized(lock) {
            this.scope = scope
            val current = active
            val reusable =
                activeJob?.isActive == true &&
                    current != null &&
                    current.key == request.key &&
                    current.demand === request.demand &&
                    !current.cancelled &&
                    !current.demand.isFinished() &&
                    !draining
            stopAll = false
            if (reusable && pending == null) return current.ready
            superseded = pending
            if (activeJob?.isCompleted == false) {
                pending = request
                if (!reusable) {
                    current?.cancelled = true
                    cancellation = activeCancellation
                }
            } else {
                activeJob?.let(::clearActiveOwnerLocked)
                pending = request
                launchPendingIfIdleLocked()
            }
        }
        superseded?.ready?.completeExceptionally(CancellationException("回填请求已被新请求取代"))
        cancellation?.cancel()
        return request.ready
    }

    private fun launchLocked(
        scope: CoroutineScope,
        request: PrefetchRequest,
    ) {
        val cancellation = SourceCancellation()
        active = request
        activeCancellation = cancellation
        val job = scope.launch(Dispatchers.IO) { execute(request, cancellation) { synchronized(lock) { stopAll } } }
        activeJob = job
        job.invokeOnCompletion { onCompleted(request, job) }
    }

    private fun onCompleted(
        request: PrefetchRequest,
        job: Job,
    ) {
        synchronized(lock) {
            if (!clearActiveOwnerLocked(job)) return
            if (draining) {
                finishReady(request)
                return
            }
            val next = pending
            if (next != null && stopAll) {
                pending = null
                next.ready.completeExceptionally(CancellationException("prefetch cancelled"))
            } else {
                launchPendingIfIdleLocked()
                if (next == null) finishReady(request)
            }
        }
    }

    private fun finishReady(request: PrefetchRequest) {
        if (!request.ready.isCompleted) request.ready.completeExceptionally(CancellationException("回填已结束"))
    }

    private fun clearActiveOwnerLocked(job: Job): Boolean {
        if (activeJob !== job) return false
        activeJob = null
        active = null
        activeCancellation = null
        return true
    }

    private fun launchPendingIfIdleLocked(): Boolean {
        if (activeJob != null || draining || stopAll) return false
        val request = pending ?: return false
        val currentScope = scope ?: return false
        pending = null
        launchLocked(currentScope, request)
        return true
    }

    suspend fun cancelAllAndWait(keepPending: Boolean): Boolean =
        withContext(NonCancellable) {
            var cancelledAnything = false
            synchronized(lock) { draining = true }
            try {
                var rounds = 0
                while (rounds++ < MAX_DRAIN_ROUNDS) {
                    val token = synchronized(lock) { activeTokenLocked() } ?: break
                    cancelledAnything = true
                    val cancellation =
                        synchronized(lock) {
                            active?.cancelled = true
                            activeCancellation
                        }
                    cancellation?.cancel()
                    token.job.join()
                    synchronized(lock) { clearActiveOwnerLocked(token.job) }
                }
            } finally {
                val toFail: PrefetchRequest?
                synchronized(lock) {
                    draining = false
                    stopAll = false
                    toFail = if (keepPending) null else pending
                    if (!keepPending) pending = null else launchPendingIfIdleLocked()
                }
                toFail?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
            }
            cancelledAnything
        }

    suspend fun cancelKeysAndWait(keys: Collection<String>): Boolean {
        if (keys.isEmpty()) return false
        var dropped: PrefetchRequest? = null
        val token =
            synchronized(lock) {
                pending?.takeIf { it.key in keys }?.let {
                    dropped = it
                    pending = null
                }
                activeTokenLocked()?.takeIf { it.key in keys }
            }
        dropped?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
        if (token == null) return dropped != null
        cancelAndWaitOwner(token)
        return true
    }

    private suspend fun cancelAndWaitOwner(token: OwnerToken) =
        withContext(NonCancellable) {
            val sameKeyPending: PrefetchRequest?
            synchronized(lock) {
                if (activeJob !== token.job) return@withContext
                active?.cancelled = true
                sameKeyPending = pending?.takeIf { it.key == token.key }
                if (sameKeyPending != null) pending = null
                if (pending == null) stopAll = true
            }
            sameKeyPending?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
            token.cancellation.cancel()
            token.job.join()
            synchronized(lock) {
                clearActiveOwnerLocked(token.job)
                if (!launchPendingIfIdleLocked() && activeJob == null) stopAll = false
            }
        }

    private class OwnerToken(
        val job: Job,
        val cancellation: SourceCancellation,
        val key: String,
    )

    private fun activeTokenLocked(): OwnerToken? {
        val job = activeJob ?: return null
        val cancellation = activeCancellation ?: return null
        val key = active?.key ?: return null
        return OwnerToken(job, cancellation, key)
    }

    fun requestCancel(key: String?) {
        var cancellation: SourceCancellation? = null
        var dropped: PrefetchRequest? = null
        synchronized(lock) {
            if (key == null || pending?.key == key) {
                dropped = pending
                pending = null
            }
            if (key == null) stopAll = true
            if (key == null || active?.key == key) {
                active?.cancelled = true
                cancellation = activeCancellation
            }
        }
        dropped?.ready?.completeExceptionally(CancellationException("prefetch cancelled"))
        cancellation?.cancel()
    }

    private companion object {
        const val MAX_DRAIN_ROUNDS = 4
    }
}
