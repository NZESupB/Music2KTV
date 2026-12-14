package com.music2ktv.data.vocal

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 仅本应用可绑定的推理进程；同步 C API 在 Binder 线程运行，主线程可随时结束进程。 */
internal class VocalInferenceService : Service() {
    private var separator: SherpaSeparator? = null
    private val inferenceLock = Any()
    private val binder =
        object : Binder() {
            override fun onTransact(
                code: Int,
                data: Parcel,
                reply: Parcel?,
                flags: Int,
            ): Boolean {
                if (code !in PID..SEPARATE) return super.onTransact(code, data, reply, flags)
                check(getCallingUid() == Process.myUid()) { "无权调用推理服务" }
                data.enforceInterface(DESCRIPTOR)
                requireNotNull(reply)
                when (code) {
                    PID -> {
                        reply.writeNoException()
                        reply.writeInt(Process.myPid())
                    }
                    INITIALIZE -> {
                        val directory = File(requireNotNull(data.readString()))
                        check(directory.canonicalPath.startsWith(filesDir.canonicalPath + File.separator)) { "模型不在应用私有目录" }
                        val threads = data.readInt()
                        synchronized(inferenceLock) {
                            check(separator == null) { "隔离推理器已初始化" }
                            separator =
                                try {
                                    SherpaSeparator(directory, threads)
                                } catch (error: LinkageError) {
                                    throw IllegalStateException("原生推理库加载失败（${error.javaClass.simpleName}）", error)
                                }
                        }
                        reply.writeNoException()
                    }
                    SEPARATE -> {
                        val directory = File(requireNotNull(data.readString()))
                        val frameCount = data.readInt()
                        val sampleRate = data.readInt()
                        check(directory.canonicalPath.startsWith(cacheDir.canonicalPath + File.separator + "vocal-ipc-")) {
                            "分块不在应用私有推理目录"
                        }
                        require(frameCount in 1..SherpaSeparator.MAX_SAMPLES)
                        val left = readFloatFile(File(directory, "left.f32"), frameCount)
                        val right = readFloatFile(File(directory, "right.f32"), frameCount)
                        val output =
                            synchronized(inferenceLock) {
                                checkNotNull(separator) { "隔离推理器未初始化" }.separate(left, right, sampleRate)
                            }
                        output.forEachIndexed { channel, samples ->
                            val bytes = ByteBuffer.allocate(samples.size * 4).order(ByteOrder.LITTLE_ENDIAN)
                            samples.forEach { bytes.putFloat(it) }
                            File(directory, "accompaniment-$channel.f32").writeBytes(bytes.array())
                        }
                        reply.writeNoException()
                    }
                }
                return true
            }
        }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        // 正常取消由客户端按已确认 PID 终止进程；生命周期回调不能杀死刚重绑的新会话。
        // 意外失去客户端时也不在主线程等待同步推理的锁。
        val retired = separator
        separator = null
        Thread({ retired?.close() }, "vocal-release").start()
        super.onDestroy()
    }

    companion object {
        const val DESCRIPTOR = "com.music2ktv.data.vocal.INFERENCE"
        const val PID = IBinder.FIRST_CALL_TRANSACTION
        const val INITIALIZE = PID + 1
        const val SEPARATE = PID + 2

        private fun readFloatFile(
            file: File,
            frames: Int,
        ): FloatArray {
            require(file.length() == frames * 4L) { "隔离推理输入损坏" }
            val bytes = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            return FloatArray(frames) { bytes.float }
        }
    }
}
