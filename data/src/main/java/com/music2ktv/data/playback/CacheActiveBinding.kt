package com.music2ktv.data.playback

import com.music2ktv.engine.io.DiskCachePolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

internal class CacheActiveBinding(
    private val notifyCommitSignal: () -> Unit,
) {
    private val lock = Any()
    private var active: Binding? = null
    private var pending: Binding? = null
    private val reservedKeys = HashMap<String, DeletionSlot>()

    private class Binding(
        val key: String,
        val contentBytes: Long,
        val token: Any,
    )

    private class DeletionSlot {
        var aborted = false
        var committing = false
        var done: CompletableDeferred<Unit>? = null
    }

    fun setActive(
        key: String?,
        contentBytes: Long,
    ) {
        synchronized(lock) {
            if (key == null) {
                active = null
                pending = null
            } else {
                bindLocked(Binding(key, contentBytes, Any()))
            }
        }
        notifyCommitSignal()
    }

    private fun bindLocked(binding: Binding): DeletionSlot? {
        val slot = reservedKeys[binding.key]
        if (slot?.committing == true) {
            if (active?.key != binding.key) active = null
            pending = binding
        } else {
            if (slot != null) slot.aborted = true
            pending = null
            active = binding
        }
        return slot
    }

    suspend fun publishActiveSuspended(
        key: String?,
        contentBytes: Long,
    ): Boolean {
        if (key == null) {
            setActive(null, 0L)
            return true
        }
        val binding = Binding(key, contentBytes, Any())
        while (true) {
            var waitFor: CompletableDeferred<Unit>? = null
            synchronized(lock) {
                val slot = bindLocked(binding)
                if (slot != null) {
                    waitFor = slot.done ?: CompletableDeferred<Unit>().also { slot.done = it }
                }
            }
            notifyCommitSignal()
            val deferred = waitFor ?: return true
            try {
                deferred.await()
            } catch (error: CancellationException) {
                synchronized(lock) {
                    if (pending?.token === binding.token) pending = null
                    if (active?.token === binding.token) active = null
                }
                notifyCommitSignal()
                throw error
            }
            val result =
                synchronized(lock) {
                    when {
                        active?.token === binding.token && active?.key == key && key !in reservedKeys -> true
                        pending?.token !== binding.token && active?.token !== binding.token -> false
                        else -> null
                    }
                }
            if (result != null) return result
        }
    }

    fun isCacheable(maxBytes: Long): Boolean =
        synchronized(lock) {
            active?.let { DiskCachePolicy.isCacheable(it.contentBytes, maxBytes) } == true
        }

    fun isActiveKey(key: String?): Boolean = synchronized(lock) { key != null && active?.key == key }

    fun currentKey(): String? = synchronized(lock) { active?.key }

    fun reserveDeletion(key: String): Boolean =
        synchronized(lock) {
            if (active?.key == key || key in reservedKeys) {
                false
            } else {
                reservedKeys[key] = DeletionSlot()
                true
            }
        }

    fun reserveActiveDrop(key: String): Boolean {
        val reserved =
            synchronized(lock) {
                if (pending?.key == key) pending = null
                if (active?.key == key) active = null
                if (key in reservedKeys) {
                    false
                } else {
                    reservedKeys[key] = DeletionSlot()
                    true
                }
            }
        notifyCommitSignal()
        return reserved
    }

    fun commitDeletion(key: String): Boolean =
        synchronized(lock) {
            val slot = reservedKeys[key] ?: return false
            if (slot.aborted || active?.key == key) return false
            slot.committing = true
            true
        }

    fun isDeletionAborted(key: String): Boolean =
        synchronized(lock) {
            val slot = reservedKeys[key] ?: return true
            slot.aborted || active?.key == key
        }

    fun releaseDeletion(key: String) {
        val done =
            synchronized(lock) {
                val slot = reservedKeys.remove(key)
                val binding = pending
                if (binding?.key == key) {
                    pending = null
                    active = binding
                }
                slot?.done
            }
        notifyCommitSignal()
        done?.complete(Unit)
    }
}
