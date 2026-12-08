package com.music2ktv.data.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.source.SourceReadIntent
import com.music2ktv.data.source.SourceRepository
import com.music2ktv.engine.image.AmbientColors
import com.music2ktv.engine.image.AmbientPalette
import com.music2ktv.engine.tags.CoverRef
import com.music2ktv.engine.tags.TagReader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/** 限制封面/自定义图片的读取大小；位图解码及降采样由 app 渲染层完成。 */
class ArtworkRepository(
    private val context: Context,
    private val sources: SourceRepository,
) {
    private val client = OkHttpClient.Builder().callTimeout(12, TimeUnit.SECONDS).build()

    suspend fun read(
        song: SongEntity?,
        imageUri: String? = null,
    ): ByteArray? =
        withContext(Dispatchers.IO) {
            if (!imageUri.isNullOrBlank()) {
                val uri = Uri.parse(imageUri)
                when (uri.scheme) {
                    "http", "https" -> {
                        // 地址可能来自手机导入或编辑中的草稿，无法解析时按读取失败展示，不能让异常穿透渲染协程
                        val url = imageUri.toHttpUrlOrNull() ?: throw IOException("图片地址无效：$imageUri")
                        client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                            if (!response.isSuccessful) throw IOException("图片读取失败 HTTP ${response.code}")
                            response.body.byteStream().use(::limited)
                        }
                    }
                    "content" -> context.contentResolver.openInputStream(uri)?.use(::limited) ?: throw IOException("无法打开图片")
                    "file", null -> File(uri.path ?: imageUri).inputStream().use(::limited)
                    else -> throw IOException("不支持的图片地址")
                }
            } else if (song?.coverOffset != null && song.coverLength != null && song.coverMime != null) {
                if (song.coverLength > MAX_BYTES) throw IOException("封面超过 8MB")
                sources.openFs(sources.config(song.sourceId)).use { fs ->
                    fs.openRandomAccess(song.path, song.size, SourceReadIntent.METADATA).use { source ->
                        TagReader.readCover(
                            source,
                            CoverRef(song.coverOffset, song.coverLength, song.coverMime),
                        )
                    }
                }
            } else {
                null
            }
        }

    /** 从已降采样的封面 Bitmap 缩小至 <=32×32 提取深色氛围渐变，避免重复解码字节流；调用方保留原 Bitmap 所有权。 */
    fun extractAmbientColorsFromBitmap(decoded: Bitmap): AmbientColors? {
        if (decoded.width <= 0 || decoded.height <= 0) return null
        val targetW = minOf(decoded.width, 32).coerceAtLeast(1)
        val targetH = minOf(decoded.height, 32).coerceAtLeast(1)
        val tiny =
            if (decoded.width == targetW && decoded.height == targetH) {
                decoded
            } else {
                Bitmap.createScaledBitmap(decoded, targetW, targetH, true)
            }
        return try {
            val pixels = IntArray(targetW * targetH)
            tiny.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
            AmbientPalette.extract(pixels)
        } finally {
            if (tiny !== decoded) tiny.recycle()
        }
    }

    /** 在后台线程将图片字节流降采样至 32×32 并提取深色氛围渐变，失败时返回 null。 */
    suspend fun extractAmbientColors(bytes: ByteArray): AmbientColors? =
        withContext(Dispatchers.Default) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext null
            var sampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sampleSize > 64) sampleSize *= 2
            val opts =
                BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@withContext null
            try {
                extractAmbientColorsFromBitmap(decoded)
            } finally {
                decoded.recycle()
            }
        }

    private fun limited(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return out.toByteArray()
            if (out.size() + n > MAX_BYTES) throw IOException("图片超过 8MB")
            out.write(buffer, 0, n)
        }
    }

    companion object {
        private const val MAX_BYTES = 8 * 1024 * 1024
    }
}
