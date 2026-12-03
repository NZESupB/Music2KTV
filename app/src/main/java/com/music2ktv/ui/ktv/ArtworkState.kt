package com.music2ktv.ui.ktv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.library.ArtworkRepository
import com.music2ktv.engine.image.AmbientColors
import com.music2ktv.engine.image.ImageFilters
import com.music2ktv.engine.template.BackgroundSpec
import com.music2ktv.engine.template.BackgroundType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

data class ArtworkState(
    val bitmap: ImageBitmap? = null,
    val cover: ImageBitmap? = null,
    val ambient: AmbientColors? = null,
    val coverError: String? = null,
    val backgroundError: String? = null,
) {
    val error: String?
        get() = combineArtworkErrors(backgroundError, coverError)
}

private data class CoverLoadState(
    val cover: ImageBitmap? = null,
    val ambient: AmbientColors? = null,
    val error: String? = null,
)

private data class BackgroundLoadState(
    val bitmap: ImageBitmap? = null,
    val error: String? = null,
)

internal sealed interface BackgroundRequest {
    data object None : BackgroundRequest

    data class BlurredCover(
        val songId: Long,
        val modifiedMs: Long,
    ) : BackgroundRequest

    data class CustomImage(
        val imageUri: String,
    ) : BackgroundRequest
}

internal fun resolveBackgroundRequest(
    song: SongEntity?,
    spec: BackgroundSpec,
    loadCover: Boolean,
): BackgroundRequest {
    val imageUri = spec.imageUri
    return when {
        spec.type == BackgroundType.IMAGE && !imageUri.isNullOrBlank() ->
            BackgroundRequest.CustomImage(imageUri)
        !loadCover && spec.type == BackgroundType.BLURRED_COVER && song != null ->
            BackgroundRequest.BlurredCover(song.id, song.modifiedMs)
        else -> BackgroundRequest.None
    }
}

internal fun combineArtworkErrors(
    backgroundError: String?,
    coverError: String?,
): String? = listOfNotNull(backgroundError, coverError).filter { it.isNotBlank() }.joinToString("；").ifEmpty { null }

@Composable
fun rememberArtwork(
    repository: ArtworkRepository,
    song: SongEntity?,
    spec: BackgroundSpec,
    loadCover: Boolean = false,
): State<ArtworkState> {
    val currentSong by rememberUpdatedState(song)
    val coverState =
        produceState(
            CoverLoadState(),
            song?.id,
            song?.modifiedMs,
            loadCover,
        ) {
            value = CoverLoadState()
            val target = currentSong
            if (!loadCover || target == null) return@produceState
            try {
                val coverBytes = repository.read(target, null) ?: return@produceState
                value =
                    withContext(Dispatchers.Default) {
                        val decodedCover = decodeSampledBitmap(coverBytes, maxSide = 512, mutable = false)
                        val ambient = repository.extractAmbientColorsFromBitmap(decodedCover)
                        CoverLoadState(
                            cover = decodedCover.asImageBitmap(),
                            ambient = ambient,
                        )
                    }
            } catch (e: IOException) {
                value = CoverLoadState(error = e.message ?: "封面读取失败")
            } catch (e: SecurityException) {
                value = CoverLoadState(error = "没有读取封面的权限")
            }
        }

    val bgRequest =
        remember(song?.id, song?.modifiedMs, spec.type, spec.imageUri, loadCover) {
            resolveBackgroundRequest(song, spec, loadCover)
        }
    val bgState =
        produceState(
            BackgroundLoadState(),
            bgRequest,
        ) {
            value = BackgroundLoadState()
            when (bgRequest) {
                BackgroundRequest.None -> return@produceState
                is BackgroundRequest.BlurredCover -> {
                    val target = currentSong ?: return@produceState
                    try {
                        val bgBytes = repository.read(target, null) ?: return@produceState
                        value =
                            withContext(Dispatchers.Default) {
                                val decoded = decodeSampledBitmap(bgBytes, maxSide = 640, mutable = true)
                                val w = minOf(decoded.width, 320)
                                val h = maxOf(1, (decoded.height * w.toFloat() / decoded.width).toInt())
                                val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
                                val small =
                                    if (scaled.isMutable && scaled.config == Bitmap.Config.ARGB_8888) {
                                        scaled
                                    } else {
                                        scaled.copy(Bitmap.Config.ARGB_8888, true).also {
                                            if (scaled !== decoded) scaled.recycle()
                                        }
                                    }
                                if (decoded !== small) decoded.recycle()
                                val pixels = IntArray(w * h)
                                small.getPixels(pixels, 0, w, 0, 0, w, h)
                                ImageFilters.blur(pixels, w, h, 12)
                                small.setPixels(pixels, 0, w, 0, 0, w, h)
                                BackgroundLoadState(bitmap = small.asImageBitmap())
                            }
                    } catch (e: IOException) {
                        value = BackgroundLoadState(error = e.message ?: "背景读取失败")
                    } catch (e: SecurityException) {
                        value = BackgroundLoadState(error = "没有读取背景图片的权限")
                    }
                }
                is BackgroundRequest.CustomImage -> {
                    try {
                        val bgBytes = repository.read(null, bgRequest.imageUri) ?: return@produceState
                        value =
                            withContext(Dispatchers.Default) {
                                val decoded = decodeSampledBitmap(bgBytes, maxSide = 640, mutable = false)
                                BackgroundLoadState(bitmap = decoded.asImageBitmap())
                            }
                    } catch (e: IOException) {
                        value = BackgroundLoadState(error = e.message ?: "背景读取失败")
                    } catch (e: SecurityException) {
                        value = BackgroundLoadState(error = "没有读取背景图片的权限")
                    }
                }
            }
        }

    return remember(coverState, bgState) {
        derivedStateOf {
            ArtworkState(
                bitmap = bgState.value.bitmap,
                cover = coverState.value.cover,
                ambient = coverState.value.ambient,
                coverError = coverState.value.error,
                backgroundError = bgState.value.error,
            )
        }
    }
}

private fun decodeSampledBitmap(
    data: ByteArray,
    maxSide: Int,
    mutable: Boolean,
): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("图片格式无法识别")
    val sample =
        BitmapFactory.Options().apply {
            inSampleSize = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / inSampleSize > maxSide) inSampleSize *= 2
            inMutable = mutable
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
    return BitmapFactory.decodeByteArray(data, 0, data.size, sample) ?: throw IOException("图片解码失败")
}
