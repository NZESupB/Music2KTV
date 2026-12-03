package com.music2ktv.ui.ktv

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.music2ktv.data.db.SongEntity
import com.music2ktv.data.library.ArtworkRepository
import com.music2ktv.engine.image.AmbientColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException

data class ArtworkState(
    val cover: ImageBitmap? = null,
    val ambient: AmbientColors? = null,
    val error: String? = null,
)

internal data class CoverRequest(
    val songId: Long,
    val modifiedMs: Long,
)

internal fun resolveCoverRequest(song: SongEntity?): CoverRequest? =
    if (song != null && song.coverOffset != null && song.coverLength != null && song.coverMime != null) {
        CoverRequest(song.id, song.modifiedMs)
    } else {
        null
    }

@Composable
fun rememberArtwork(
    repository: ArtworkRepository,
    song: SongEntity?,
): State<ArtworkState> {
    val currentSong by rememberUpdatedState(song)
    val request =
        remember(song?.id, song?.modifiedMs, song?.coverOffset, song?.coverLength, song?.coverMime) {
            resolveCoverRequest(song)
        }
    return produceState(ArtworkState(), request) {
        value = ArtworkState()
        val target = currentSong
        if (request == null || target == null) return@produceState
        try {
            val coverBytes = repository.read(target, null) ?: return@produceState
            value =
                withContext(Dispatchers.Default) {
                    val decodedCover = decodeSampledBitmap(coverBytes, maxSide = 512)
                    val ambient = repository.extractAmbientColorsFromBitmap(decodedCover)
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
