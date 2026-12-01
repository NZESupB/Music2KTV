package com.music2ktv.ui.ktv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.library.ArtworkRepository
import com.music2ktv.engine.image.ImageFilters
import com.music2ktv.engine.template.BackgroundSpec
import com.music2ktv.engine.template.BackgroundType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

data class ArtworkState(
    val bitmap: ImageBitmap? = null,
    val error: String? = null,
)

@Composable
fun rememberArtwork(
    repository: ArtworkRepository,
    song: SongEntity?,
    spec: BackgroundSpec,
): State<ArtworkState> =
    produceState(ArtworkState(), song?.id, song?.modifiedMs, spec.type, spec.imageUri) {
        value = ArtworkState()
        if (spec.type != BackgroundType.BLURRED_COVER && spec.type != BackgroundType.IMAGE) return@produceState
        try {
            val data = repository.read(song, if (spec.type == BackgroundType.IMAGE) spec.imageUri else null) ?: return@produceState
            value =
                withContext(Dispatchers.Default) {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("图片格式无法识别")
                    val sample =
                        BitmapFactory.Options().apply {
                            inSampleSize = 1
                            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > 640) inSampleSize *= 2
                            inMutable = true
                            inPreferredConfig = Bitmap.Config.ARGB_8888
                        }
                    val decoded = BitmapFactory.decodeByteArray(data, 0, data.size, sample) ?: throw IOException("图片解码失败")
                    val bitmap =
                        if (spec.type == BackgroundType.BLURRED_COVER) {
                            val w = minOf(decoded.width, 320)
                            val h = maxOf(1, (decoded.height * w.toFloat() / decoded.width).toInt())
                            val small = Bitmap.createScaledBitmap(decoded, w, h, true).copy(Bitmap.Config.ARGB_8888, true)
                            val pixels = IntArray(w * h)
                            small.getPixels(pixels, 0, w, 0, 0, w, h)
                            ImageFilters.blur(pixels, w, h, 12)
                            small.setPixels(pixels, 0, w, 0, 0, w, h)
                            small
                        } else {
                            decoded
                        }
                    ArtworkState(bitmap.asImageBitmap())
                }
        } catch (e: IOException) {
            value = ArtworkState(error = e.message ?: "背景读取失败")
        } catch (e: SecurityException) {
            value = ArtworkState(error = "没有读取背景图片的权限")
        }
    }
