package com.music2ktv.data.vocal

import android.content.Context
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** 模型与音频缓存分开存放；仅校验完整的模型目录对推理任务可见。 */
class VocalModelRepository internal constructor(
    private val root: File,
    private val client: OkHttpClient,
    private val modelUrl: String = MODEL_URL,
) {
    constructor(context: Context) : this(
        File(context.filesDir, "vocal-models"),
        OkHttpClient
            .Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build(),
    )

    suspend fun ensureReady(onProgress: (Long, Long) -> Unit = { _, _ -> }): File =
        modelLock.withLock {
            coroutineScope {
                async(Dispatchers.IO) {
                    check(root.isDirectory || root.mkdirs()) { "无法创建 AI 模型目录" }
                    val modelDir = File(root, MODEL_VERSION)
                    if (validModels(modelDir)) return@async modelDir
                    val archive = File(root, "$MODEL_VERSION.download")
                    val staging = File(root, "$MODEL_VERSION.part")
                    try {
                        staging.deleteRecursively()
                        download(archive, onProgress)
                        check(sha256(archive) == ARCHIVE_SHA256) { "AI 模型下载校验失败，请重新开启消人声" }
                        check(staging.mkdirs()) { "无法创建 AI 模型临时目录" }
                        try {
                            extract(archive, staging)
                        } catch (error: LinkageError) {
                            throw IllegalStateException("AI 模型解压组件加载失败（${error.javaClass.simpleName}）", error)
                        }
                        check(validModels(staging)) { "AI 模型文件校验失败" }
                        currentCoroutineContext().ensureActive()
                        check(!modelDir.exists() || modelDir.deleteRecursively()) { "无法替换损坏的 AI 模型" }
                        check(staging.renameTo(modelDir)) { "无法提交 AI 模型文件" }
                        modelDir
                    } finally {
                        archive.delete()
                        staging.deleteRecursively()
                    }
                }.await()
            }
        }

    private suspend fun download(
        output: File,
        onProgress: (Long, Long) -> Unit,
    ) = coroutineScope {
        val call = client.newCall(Request.Builder().url(modelUrl).build())
        // 取消时由独立协程中断网络；写文件始终由当前 IO owner 完成并关闭后才清理。
        val cancellation =
            launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
        try {
            currentCoroutineContext().ensureActive()
            call.execute().use { response ->
                check(response.isSuccessful) { "AI 模型下载失败（HTTP ${response.code}）" }
                val body = checkNotNull(response.body) { "AI 模型下载响应为空" }
                val total = body.contentLength()
                check(total <= MAX_ARCHIVE_BYTES) { "AI 模型下载文件超出上限" }
                body.byteStream().use { input ->
                    output.outputStream().use { target ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = 0L
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            downloaded += count
                            check(downloaded <= MAX_ARCHIVE_BYTES) { "AI 模型下载文件超出上限" }
                            target.write(buffer, 0, count)
                            onProgress(downloaded, total)
                        }
                    }
                }
            }
        } finally {
            cancellation.cancel()
        }
    }

    private suspend fun extract(
        archive: File,
        destination: File,
    ) {
        archive.inputStream().buffered().use { compressed ->
            TarArchiveInputStream(BZip2CompressorInputStream(compressed)).use { tar ->
                var entry = tar.nextEntry
                val extracted = mutableSetOf<String>()
                while (entry != null) {
                    val currentEntry = entry
                    currentCoroutineContext().ensureActive()
                    if (!currentEntry.isDirectory) {
                        val name = currentEntry.name.substringAfterLast('/')
                        check(name in MODEL_HASHES && currentEntry.isFile && !currentEntry.isSymbolicLink && !currentEntry.isLink) {
                            "AI 模型压缩包包含未知文件"
                        }
                        check(currentEntry.size in 1..MAX_MODEL_BYTES && extracted.add(name)) { "AI 模型压缩包格式异常" }
                        File(destination, name).outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var written = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val count = tar.read(buffer)
                                if (count < 0) break
                                written += count
                                check(written <= MAX_MODEL_BYTES) { "AI 模型解压文件超出上限" }
                                output.write(buffer, 0, count)
                            }
                            check(written == currentEntry.size) { "AI 模型压缩包已截断" }
                        }
                    }
                    entry = tar.nextEntry
                }
                check(extracted == MODEL_HASHES.keys) { "AI 模型压缩包缺少分轨模型" }
            }
        }
    }

    private suspend fun validModels(directory: File): Boolean =
        MODEL_HASHES.all { (name, hash) ->
            val file = File(directory, name)
            file.isFile && file.length() in 1..MAX_MODEL_BYTES && sha256(file) == hash
        }

    private suspend fun sha256(file: File): String {
        val hash = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                currentCoroutineContext().ensureActive()
                val count = input.read(buffer)
                if (count < 0) break
                hash.update(buffer, 0, count)
            }
        }
        return hash.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val MODEL_VERSION = "spleeter-2stems-fp16-v1"
        private const val MODEL_URL =
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/source-separation-models/" +
                "sherpa-onnx-spleeter-2stems-fp16.tar.bz2"
        private const val ARCHIVE_SHA256 = "d54561979bd2e08a51e7dbd99ac36bb47564e089eefd403636dbca93e811bba2"
        private const val MAX_ARCHIVE_BYTES = 40L * 1024 * 1024
        private const val MAX_MODEL_BYTES = 25L * 1024 * 1024
        private val modelLock = Mutex()
        private val MODEL_HASHES =
            mapOf(
                "vocals.fp16.onnx" to "24cef84aedcd1fe87c0b743ef3370ad34dc1fabf6c9014d6128a75a538c7b668",
                "accompaniment.fp16.onnx" to "d14cea55793cc531a5875f5f4da08207d1c5ab9292e8e0099a104eecb014fcc0",
            )
    }
}
