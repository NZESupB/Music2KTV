package com.music2ktv.ui.components

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun PairingQr(
    url: String,
    modifier: Modifier = Modifier,
) {
    val image by produceState<ImageBitmap?>(null, url) {
        value = null
        value =
            withContext(Dispatchers.Default) {
                val matrix =
                    QRCodeWriter().encode(
                        url,
                        BarcodeFormat.QR_CODE,
                        300,
                        300,
                        mapOf(
                            EncodeHintType.MARGIN to 3,
                            EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M,
                        ),
                    )
                val pixels =
                    IntArray(
                        matrix.width * matrix.height,
                    ) { i -> if (matrix[i % matrix.width, i / matrix.width]) 0xFF000000.toInt() else 0xFFFFFFFF.toInt() }
                Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888).asImageBitmap()
            }
    }
    image?.let { Image(it, contentDescription = "手机点歌配对二维码", modifier = modifier.background(Color.White).padding(2.dp)) }
}
