package com.music2ktv.data.vocal

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** PCM 走私有临时文件，Binder 只传路径；取消时终止独立进程，不等待同步原生推理收尾。 */
internal class IsolatedVocalSeparator internal constructor(
    private val context: Context,
    private val connection: ServiceConnection,
    private val remote: IBinder,
    private val remotePid: Int,
    private val workDirectory: File,
    private val onRetired: () -> Unit,
) : Closeable {
    private val closed = AtomicBoolean()

    suspend fun separate(
        left: FloatArray,
        right: FloatArray,
        sampleRate: Int = SherpaSeparator.SAMPLE_RATE,
    ): Array<FloatArray> =
        execute {
            require(left.isNotEmpty() && left.size == right.size && left.size <= SherpaSeparator.MAX_SAMPLES)
            val request = File(workDirectory, "request-${System.nanoTime()}")
            check(request.mkdirs()) { "无法创建隔离推理目录" }
            try {
                writeFloatFile(File(request, "left.f32"), left)
                writeFloatFile(File(request, "right.f32"), right)
                transact(VocalInferenceService.SEPARATE) {
                    writeString(request.absolutePath)
                    writeInt(left.size)
                    writeInt(sampleRate)
                }
                Array(2) { channel ->
                    val output = readFloatFile(File(request, "accompaniment-$channel.f32"))
                    check(output.size == left.size) { "隔离推理输出未覆盖输入分块" }
                    output
                }
            } finally {
                if (!request.deleteRecursively() && request.exists()) {
                    android.util.Log.w("VocalIpc", "failed to remove request directory")
                }
            }
        }

    /** 幂等且不等待 Binder 计算；工作进程收到 SIGKILL 后同步推理同时退出。 */
    fun cancel() = close()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val retirementSignalled = AtomicBoolean()

        fun signalRetired() {
            if (retirementSignalled.compareAndSet(false, true)) {
                onRetired()
            }
        }
        try {
            remote.linkToDeath({ signalRetired() }, 0)
            Process.killProcess(remotePid)
        } catch (_: RemoteException) {
            signalRetired()
        }
        try {
            context.unbindService(connection)
        } catch (_: IllegalArgumentException) {
            // 连接建立与取消竞速时，connect 的取消处理可能已先解绑。
        } finally {
            if (!workDirectory.deleteRecursively() && workDirectory.exists()) {
                android.util.Log.w("VocalIpc", "failed to remove work directory")
            }
        }
    }

    private suspend fun <T> execute(operation: () -> T): T =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { close() }
            try {
                executor.execute {
                    try {
                        check(!closed.get()) { "隔离推理器已关闭" }
                        val result = operation()
                        if (continuation.isActive) continuation.resume(result)
                    } catch (error: Throwable) {
                        if (continuation.isActive) continuation.resumeWithException(error)
                    }
                }
            } catch (error: RejectedExecutionException) {
                if (continuation.isActive) continuation.resumeWithException(error)
            }
        }

    private fun transact(
        code: Int,
        writeRequest: Parcel.() -> Unit,
    ) {
        check(!closed.get()) { "隔离推理器已关闭" }
        val request = Parcel.obtain()
        val response = Parcel.obtain()
        try {
            request.writeInterfaceToken(VocalInferenceService.DESCRIPTOR)
            request.writeRequest()
            check(remote.transact(code, request, response, 0)) { "隔离推理服务不支持该请求" }
            response.readException()
        } finally {
            response.recycle()
            request.recycle()
        }
    }

    companion object {
        private val executor =
            ThreadPoolExecutor(
                1,
                2,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(8),
                { runnable -> Thread(runnable, "vocal-ipc").apply { isDaemon = true } },
                ThreadPoolExecutor.AbortPolicy(),
            )
        private val connectionMutex = Mutex()

        suspend fun create(
            context: Context,
            modelDirectory: File,
            threads: Int = 2,
        ): IsolatedVocalSeparator = open(context, modelDirectory, threads)

        suspend fun open(
            context: Context,
            modelDirectory: File,
            threads: Int = 2,
        ): IsolatedVocalSeparator {
            withTimeout(15_000) { connectionMutex.lock() }
            val retirementSignalled = AtomicBoolean()
            val releaseConnection = {
                if (retirementSignalled.compareAndSet(false, true)) connectionMutex.unlock()
            }
            var retainedLock = false
            try {
                cleanupOrphanWorkDirectories(context.applicationContext.cacheDir)
                val result =
                    withTimeout(15_000) {
                        connect(context.applicationContext, releaseConnection)
                    }
                retainedLock = true
                return try {
                    result.execute {
                        result.transact(VocalInferenceService.INITIALIZE) {
                            writeString(modelDirectory.absolutePath)
                            writeInt(threads)
                        }
                    }
                    result
                } catch (error: Throwable) {
                    result.close()
                    throw error
                }
            } finally {
                if (!retainedLock) releaseConnection()
            }
        }

        private fun cleanupOrphanWorkDirectories(cacheDir: File) {
            val entries = cacheDir.listFiles() ?: throw IOException("无法读取隔离推理缓存目录")
            entries.filter { it.isDirectory && it.name.startsWith("vocal-ipc-") }.forEach { directory ->
                if (!directory.deleteRecursively() && directory.exists()) {
                    throw IOException("无法清理孤立的隔离推理目录：${directory.name}")
                }
            }
        }

        private suspend fun connect(
            context: Context,
            onRetired: () -> Unit,
        ): IsolatedVocalSeparator =
            suspendCancellableCoroutine { continuation ->
                val work = File(context.cacheDir, "vocal-ipc-${System.nanoTime()}")
                if (!work.mkdirs()) {
                    continuation.resumeWithException(IllegalStateException("无法创建隔离推理目录"))
                    return@suspendCancellableCoroutine
                }
                val bound = AtomicBoolean()
                lateinit var connection: ServiceConnection

                fun unbind() {
                    if (bound.compareAndSet(true, false)) context.unbindService(connection)
                    work.deleteRecursively()
                    onRetired()
                }
                connection =
                    object : ServiceConnection {
                        override fun onServiceConnected(
                            name: ComponentName,
                            service: IBinder,
                        ) {
                            try {
                                val pid = remotePid(service)
                                check(pid > 0 && pid != Process.myPid()) { "推理服务必须运行于独立进程" }
                                val result = IsolatedVocalSeparator(context, connection, service, pid, work, onRetired)
                                if (continuation.isActive) {
                                    continuation.resume(result) { _, value, _ -> value.close() }
                                } else {
                                    result.close()
                                }
                            } catch (error: Exception) {
                                unbind()
                                if (continuation.isActive) continuation.resumeWithException(error)
                            }
                        }

                        override fun onServiceDisconnected(name: ComponentName) {
                            if (continuation.isActive) {
                                unbind()
                                continuation.resumeWithException(IllegalStateException("隔离推理服务已断开"))
                            }
                        }

                        override fun onBindingDied(name: ComponentName) {
                            if (continuation.isActive) {
                                unbind()
                                continuation.resumeWithException(IllegalStateException("隔离推理服务已终止"))
                            }
                        }

                        override fun onNullBinding(name: ComponentName) {
                            unbind()
                            if (continuation.isActive) continuation.resumeWithException(IllegalStateException("隔离推理服务未提供接口"))
                        }
                    }
                bound.set(context.bindService(Intent(context, VocalInferenceService::class.java), connection, Context.BIND_AUTO_CREATE))
                if (!bound.get()) {
                    work.deleteRecursively()
                    continuation.resumeWithException(IllegalStateException("无法启动隔离推理服务"))
                }
                continuation.invokeOnCancellation { unbind() }
            }

        private fun remotePid(remote: IBinder): Int {
            val request = Parcel.obtain()
            val response = Parcel.obtain()
            try {
                request.writeInterfaceToken(VocalInferenceService.DESCRIPTOR)
                check(remote.transact(VocalInferenceService.PID, request, response, 0)) { "隔离推理服务不支持进程查询" }
                response.readException()
                return response.readInt()
            } finally {
                response.recycle()
                request.recycle()
            }
        }

        private fun writeFloatFile(
            file: File,
            samples: FloatArray,
        ) {
            val bytes = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            samples.forEach { sample ->
                require(sample.isFinite()) { "隔离推理输入包含无效采样" }
                bytes.putFloat(sample)
            }
            file.writeBytes(bytes.array())
        }

        private fun readFloatFile(file: File): FloatArray {
            check(file.length() in 4..SherpaSeparator.MAX_SAMPLES * 4L && file.length() % 4 == 0L) { "隔离推理输出损坏" }
            val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(bytes.remaining() / 4) { bytes.float }
        }
    }
}
