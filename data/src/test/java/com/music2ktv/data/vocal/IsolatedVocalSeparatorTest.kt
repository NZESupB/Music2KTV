package com.music2ktv.data.vocal

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowProcess
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class IsolatedVocalSeparatorTest {
    @Test
    fun pcmFileRoundTripPreservesSamplesOutsideBinderPayload() =
        runBlocking {
            val root = File(RuntimeEnvironment.getApplication().cacheDir, "isolated-roundtrip").apply { mkdirs() }
            val context = TestContext(RuntimeEnvironment.getApplication())
            val binder =
                object : Binder() {
                    override fun onTransact(
                        code: Int,
                        data: Parcel,
                        reply: Parcel?,
                        flags: Int,
                    ): Boolean {
                        assertEquals(VocalInferenceService.SEPARATE, code)
                        data.enforceInterface(VocalInferenceService.DESCRIPTOR)
                        val request = File(requireNotNull(data.readString()))
                        val frames = data.readInt()
                        assertEquals(44_100, data.readInt())
                        repeat(2) { channel ->
                            val source = File(request, if (channel == 0) "left.f32" else "right.f32")
                            assertEquals(frames * 4L, source.length())
                            File(request, "accompaniment-$channel.f32").writeBytes(source.readBytes())
                        }
                        requireNotNull(reply).writeNoException()
                        return true
                    }
                }
            val separator = IsolatedVocalSeparator(context, connection(), binder, REMOTE_PID, root)
            try {
                val left = FloatArray(485_100) { (it % 101 - 50) / 50f }
                val right = FloatArray(left.size) { -left[it] }
                val output = separator.separate(left, right)
                assertArrayEquals(left, output[0], 0f)
                assertArrayEquals(right, output[1], 0f)
                assertTrue(root.listFiles().orEmpty().isEmpty())
            } finally {
                separator.close()
            }
            assertFalse(root.exists())
            assertEquals(1, context.unbindCount.get())
        }

    @Test
    fun cancellationDoesNotWaitForBlockingBinderAndKillsOnlyRemotePid() =
        runBlocking {
            ShadowProcess.clearKilledProcesses()
            ShadowProcess.setPid(91)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val root = File(RuntimeEnvironment.getApplication().cacheDir, "isolated-cancel").apply { mkdirs() }
            val context = TestContext(RuntimeEnvironment.getApplication())
            val binder =
                object : Binder() {
                    override fun onTransact(
                        code: Int,
                        data: Parcel,
                        reply: Parcel?,
                        flags: Int,
                    ): Boolean {
                        entered.countDown()
                        release.await(5, TimeUnit.SECONDS)
                        requireNotNull(reply).writeNoException()
                        return true
                    }
                }
            val separator = IsolatedVocalSeparator(context, connection(), binder, REMOTE_PID, root)
            val operation = async(Dispatchers.Default) { separator.separate(FloatArray(1024), FloatArray(1024)) }
            try {
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val before = System.nanoTime()
                withTimeout(1_000) { operation.cancelAndJoin() }
                assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - before) < 1_000)
                assertTrue(ShadowProcess.wasKilled(REMOTE_PID))
                assertFalse(ShadowProcess.wasKilled(91))
                assertFalse(root.exists())
                separator.close()
                assertEquals(1, context.unbindCount.get())
            } finally {
                release.countDown()
                separator.close()
            }
        }

    private class TestContext(
        base: Context,
    ) : ContextWrapper(base) {
        val unbindCount = AtomicInteger()

        override fun unbindService(conn: ServiceConnection) {
            unbindCount.incrementAndGet()
        }
    }

    private fun connection() =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName,
                service: IBinder,
            ) = Unit

            override fun onServiceDisconnected(name: ComponentName) = Unit
        }

    companion object {
        const val REMOTE_PID = 58_031
    }
}
