@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.music2ktv.data.playback

import android.content.Context
import com.music2ktv.data.settings.Preferences
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackCacheConcurrencyTest {
    private lateinit var context: Context
    private lateinit var cache: PlaybackCache

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.cacheDir.resolve("playback").deleteRecursively()
        cache = PlaybackCache(context, Preferences(context))
        cache.simpleCache()
        cache.setActive(KEY, 1024L)
    }

    @After
    fun tearDown() {
        cache.simpleCache().release()
        context.cacheDir.resolve("playback").deleteRecursively()
    }

    @Test
    fun `clearing active releases active lock before waiting for commit notification`() {
        val signal = monitor("commitSignal")
        val setterStarted = CountDownLatch(1)
        val setter = FutureTask(Callable { cache.setActive(null, 0L) })
        var reader: FutureTask<ByteArray?>? = null
        try {
            synchronized(signal) {
                val setterThread =
                    thread(isDaemon = true, name = "clear-active") {
                        setterStarted.countDown()
                        setter.run()
                    }
                assertTrue(setterStarted.await(5L, TimeUnit.SECONDS))
                awaitMonitor(setterThread, signal, Thread.State.BLOCKED)
                // 清空方已停在真实 notifyCommitSignal；真实 awaitCachedRange 仍须能读活动身份并退出。
                val waitingReader = FutureTask(Callable { cache.awaitCachedRange(KEY, 0L, 1, 10_000L) })
                reader = waitingReader
                thread(isDaemon = true, name = "metadata-reader") { waitingReader.run() }
                assertNull(waitingReader.get(2L, TimeUnit.SECONDS))
            }
        } finally {
            // 即使旧实现断言失败，也先释放外部通知锁，让两个线程正常退出，避免污染后续测试。
            setter.get(5L, TimeUnit.SECONDS)
            reader?.get(5L, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `metadata wait never holds commit signal while acquiring active lock`() {
        val activeLock = monitor("activeLock")
        val signal = monitor("commitSignal")
        val simpleCache = cache.simpleCache()
        val cacheHeld = CountDownLatch(1)
        val releaseCache = CountDownLatch(1)
        val reader = FutureTask(Callable { cache.awaitCachedRange(KEY, 0L, 1, 30_000L) })
        val readerThread = thread(isDaemon = true, name = "waiting-metadata") { reader.run() }
        var blocker: FutureTask<Unit>? = null
        var notifier: FutureTask<Unit>? = null
        try {
            awaitMonitor(readerThread, signal, Thread.State.TIMED_WAITING)
            val cacheBlocker =
                FutureTask(
                    Callable {
                        synchronized(simpleCache) {
                            cacheHeld.countDown()
                            assertTrue(releaseCache.await(10L, TimeUnit.SECONDS))
                        }
                    },
                )
            blocker = cacheBlocker
            thread(isDaemon = true, name = "hold-cache-index") { cacheBlocker.run() }
            assertTrue(cacheHeld.await(5L, TimeUnit.SECONDS))
            cache.notifyCommitSignal()
            // 读者已通过锁外 active 检查，停在真实缓存索引检查中。
            awaitMonitor(readerThread, simpleCache, Thread.State.BLOCKED)
            synchronized(activeLock) {
                releaseCache.countDown()
                awaitCondition {
                    waitingOn(readerThread, signal, Thread.State.TIMED_WAITING) ||
                        waitingOn(readerThread, activeLock, Thread.State.BLOCKED)
                }
                val commitNotifier = FutureTask(Callable { cache.notifyCommitSignal() })
                notifier = commitNotifier
                thread(isDaemon = true, name = "commit-notifier") { commitNotifier.run() }
                // 旧实现此时持 signal 等 activeLock，通知线程无法前进；新实现只在锁外等 activeLock。
                commitNotifier.get(2L, TimeUnit.SECONDS)
            }
        } finally {
            releaseCache.countDown()
            blocker?.get(5L, TimeUnit.SECONDS)
            notifier?.get(5L, TimeUnit.SECONDS)
            cache.setActive(null, 0L)
            assertNull(reader.get(5L, TimeUnit.SECONDS))
        }
    }

    private fun monitor(name: String): Any =
        PlaybackCache::class.java.getDeclaredField(name).let {
            it.isAccessible = true
            checkNotNull(it.get(cache))
        }

    private fun awaitMonitor(
        worker: Thread,
        monitor: Any,
        state: Thread.State,
    ) = awaitCondition { waitingOn(worker, monitor, state) }

    @Suppress("DEPRECATION")
    private fun waitingOn(
        worker: Thread,
        monitor: Any,
        state: Thread.State,
    ): Boolean {
        val factory = Class.forName("java.lang.management.ManagementFactory")
        val threadBeanClass = Class.forName("java.lang.management.ThreadMXBean")
        val bean = factory.getMethod("getThreadMXBean").invoke(null)
        val info = threadBeanClass.getMethod("getThreadInfo", Long::class.javaPrimitiveType).invoke(bean, worker.id) ?: return false
        val threadInfoClass = Class.forName("java.lang.management.ThreadInfo")
        val threadState = threadInfoClass.getMethod("getThreadState").invoke(info) as? Thread.State
        val lockInfo = threadInfoClass.getMethod("getLockInfo").invoke(info)
        val lockInfoClass = Class.forName("java.lang.management.LockInfo")
        val lockHash = lockInfo?.let { lockInfoClass.getMethod("getIdentityHashCode").invoke(it) as? Int }
        return threadState == state && lockHash == System.identityHashCode(monitor)
    }

    private fun awaitCondition(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5L)
        while (!condition()) {
            assertTrue("竞争线程未到达指定监视器", System.nanoTime() < deadline)
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1L))
        }
    }

    private companion object {
        const val KEY = "song:metadata-lock-order"
    }
}
