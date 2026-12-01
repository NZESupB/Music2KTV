package com.music2ktv.ui.glass

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import com.music2ktv.engine.image.ImageFilters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 背景圆斑；[soft] 为径向渐变光晕，否则为实心圆（用于让模糊效果清晰可辨）。坐标与半径均为宽度比例。 */
@Immutable
data class Blob(
    val x: Float,
    val y: Float,
    val radius: Float,
    val color: Color,
    val soft: Boolean = true,
)

/** 玻璃背后的画面来源，对应 KtvTemplate 的 BackgroundSpec（模糊封面/图片 → [Image]，渐变/纯色 → [Gradient]）。 */
@Immutable
sealed interface BackdropSource {
    data class Gradient(
        val colors: List<Color>,
        val blobs: List<Blob> = emptyList(),
    ) : BackdropSource

    data class Image(
        val bitmap: ImageBitmap,
    ) : BackdropSource
}

/** 当前屏幕的背景模糊快照及其在根布局中的位置，供 [glass] 按自身位置取对应区域。 */
@Stable
class Backdrop internal constructor() {
    var blurred: ImageBitmap? by mutableStateOf(null)
        internal set
    var originInRoot: Offset by mutableStateOf(Offset.Zero)
        internal set
    var size: IntSize by mutableStateOf(IntSize.Zero)
        internal set
}

val LocalBackdrop = staticCompositionLocalOf<Backdrop?> { null }

/**
 * 绘制全屏背景，并在后台线程生成一张降采样 + 盒式模糊的快照。
 *
 * 不用 RenderEffect/实时模糊：目标设备多为 Android 7–9 的电视盒子（无 RenderEffect，GPU 弱），
 * 4K 下逐帧模糊不可接受。快照只在背景或尺寸变化时重算，缩到约 [SNAPSHOT_WIDTH] 像素宽，
 * 放大绘制时的双线性插值再额外柔化一层，成本与屏幕分辨率无关。
 *
 * 限制：快照不包含其上方的动态层（粒子、频谱、歌词），玻璃后面的动态内容不会被模糊。
 */
@Composable
fun GlassBackdrop(
    source: BackdropSource,
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit,
) {
    val backdrop = remember { Backdrop() }
    val density = LocalDensity.current
    val size = backdrop.size
    LaunchedEffect(source, size, density) {
        if (size.width > 0 && size.height > 0) {
            backdrop.blurred = withContext(Dispatchers.Default) { renderBlurred(source, size, density) }
        }
    }
    Box(
        modifier
            .onGloballyPositioned {
                backdrop.originInRoot = it.positionInRoot()
                backdrop.size = it.size
            }.drawBehind { drawBackdropSource(source) },
    ) {
        CompositionLocalProvider(LocalBackdrop provides backdrop) { content() }
    }
}

/** 快照目标宽度（像素）。 */
private const val SNAPSHOT_WIDTH = 320f

/** 模糊半径（dp，相对全尺寸画面）。 */
internal const val BLUR_RADIUS_DP = 24f

internal fun renderBlurred(
    source: BackdropSource,
    size: IntSize,
    density: Density,
): ImageBitmap {
    val scale = min(1f, SNAPSHOT_WIDTH / size.width)
    val w = max(1, (size.width * scale).roundToInt())
    val h = max(1, (size.height * scale).roundToInt())
    val image = ImageBitmap(w, h)
    CanvasDrawScope().draw(density, LayoutDirection.Ltr, Canvas(image), Size(w.toFloat(), h.toFloat())) {
        drawBackdropSource(source)
    }
    val bitmap = image.asAndroidBitmap()
    val pixels = IntArray(w * h)
    bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
    val radius = (BLUR_RADIUS_DP * density.density * scale).roundToInt().coerceAtLeast(1)
    ImageFilters.blur(pixels, w, h, radius)
    bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    return image
}

internal fun DrawScope.drawBackdropSource(source: BackdropSource) {
    when (source) {
        is BackdropSource.Gradient -> {
            drawRect(Brush.linearGradient(source.colors, start = Offset.Zero, end = Offset(size.width, size.height)))
            for (b in source.blobs) {
                val center = Offset(b.x * size.width, b.y * size.height)
                val r = b.radius * size.width
                if (b.soft) {
                    drawCircle(Brush.radialGradient(listOf(b.color, Color.Transparent), center, r), r, center)
                } else {
                    drawCircle(b.color, r, center)
                }
            }
        }

        is BackdropSource.Image -> {
            // ContentScale.Crop：等比铺满并居中裁切
            val img = source.bitmap
            val s = max(size.width / img.width, size.height / img.height)
            val dw = (img.width * s).roundToInt()
            val dh = (img.height * s).roundToInt()
            drawImage(
                img,
                dstOffset = IntOffset(((size.width - dw) / 2).roundToInt(), ((size.height - dh) / 2).roundToInt()),
                dstSize = IntSize(dw, dh),
            )
        }
    }
}
