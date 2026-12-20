package com.music2ktv.ui.ktv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.music2ktv.engine.image.AmbientColors
import com.music2ktv.engine.image.AmbientPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

data class ArtworkState(
    val cover: ImageBitmap? = null,
    val ambient: AmbientColors? = null,
    val error: String? = null,
)

data class CoverRequest(
    val songId: Long,
    val modifiedMs: Long,
)

@Composable
fun rememberArtwork(
    request: CoverRequest?,
    load: suspend (Long) -> ByteArray?,
): State<ArtworkState> {
    val currentLoad by rememberUpdatedState(load)
    return produceState(ArtworkState(), request) {
        value = ArtworkState()
        if (request == null) return@produceState
        try {
            val coverBytes = currentLoad(request.songId) ?: return@produceState
            value =
                withContext(Dispatchers.Default) {
                    val decodedCover = decodeSampledBitmap(coverBytes, maxSide = 512)
                    val ambient = extractAmbientColors(decodedCover)
                    ArtworkState(
                        cover = decodedCover.asImageBitmap(),
                        ambient = ambient,
                    )
                }
        } catch (e: IOException) {
            value = ArtworkState(error = e.message ?: "封面读取失败")
        } catch (e: SecurityException) {
            value = ArtworkState(error = "没有读取封面的权限")
        }
    }
}

private fun extractAmbientColors(decoded: Bitmap): AmbientColors? {
    val width = minOf(decoded.width, 32).coerceAtLeast(1)
    val height = minOf(decoded.height, 32).coerceAtLeast(1)
    val tiny = if (decoded.width == width && decoded.height == height) decoded else Bitmap.createScaledBitmap(decoded, width, height, true)
    return try {
        val pixels = IntArray(width * height)
        tiny.getPixels(pixels, 0, width, 0, 0, width, height)
        AmbientPalette.extract(pixels)
    } finally {
        if (tiny !== decoded) tiny.recycle()
    }
}

private fun decodeSampledBitmap(
    data: ByteArray,
    maxSide: Int,
): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("图片格式无法识别")
    val sample =
        BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > maxSide) inSampleSize *= 2
            inMutable = false
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
    return BitmapFactory.decodeByteArray(data, 0, data.size, sample) ?: throw IOException("图片解码失败")
}
