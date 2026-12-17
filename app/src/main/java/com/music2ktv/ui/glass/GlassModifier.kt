package com.music2ktv.ui.glass

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.IntOffset
import com.music2ktv.engine.image.ImageFilters
import com.music2ktv.ui.theme.LocalLightTheme
import com.music2ktv.ui.theme.Palette
import kotlin.math.roundToInt

private val ALWAYS_FOCUSED: () -> Float = { 1f }
private val NEVER_FOCUSED: () -> Float = { 0f }

/**
 * 在组件背后绘制玻璃：取 [LocalBackdrop] 快照中与自身位置对应的区域，再叠加压暗、乳白、光泽、颗粒和渐变描边。
 * 只影响绘制，不改变布局与焦点；可聚焦组件请用 [GlassSurface]，它会传入平滑插值的 [focusedFraction]。
 */
fun Modifier.glass(
    style: GlassStyle,
    focused: Boolean = false,
): Modifier = this then GlassElement(style, if (focused) ALWAYS_FOCUSED else NEVER_FOCUSED)

/**
 * 支持绘制阶段按 [focusedFraction]（0f..1f）插值乳白填充，焦点切换时按钮子树零重组。
 */
fun Modifier.glass(
    style: GlassStyle,
    focusedFraction: () -> Float,
): Modifier = this then GlassElement(style, focusedFraction)

private data class GlassElement(
    val style: GlassStyle,
    val focusedFraction: () -> Float,
) : ModifierNodeElement<GlassNode>() {
    override fun create() = GlassNode(style, focusedFraction)

    override fun update(node: GlassNode) {
        node.update(style, focusedFraction)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "glass"
        properties["style"] = style
    }
}

private class GlassNode(
    private var style: GlassStyle,
    private var focusedFraction: () -> Float,
) : Modifier.Node(),
    DrawModifierNode,
    GlobalPositionAwareModifierNode,
    CompositionLocalConsumerModifierNode {
    private var positionInRoot = Offset.Zero
    private var cachedSize = Size.Unspecified
    private var cachedLightTheme = false
    private var path = Path()
    private var border: Brush = Brush.verticalGradient(listOf(Color.White, Color.White))
    private var gloss: Brush = Brush.verticalGradient(listOf(Color.White, Color.White))

    fun update(
        style: GlassStyle,
        focusedFraction: () -> Float,
    ) {
        val styleChanged = style != this.style
        val providerChanged = focusedFraction !== this.focusedFraction
        if (styleChanged) cachedSize = Size.Unspecified
        this.style = style
        this.focusedFraction = focusedFraction
        if (styleChanged || providerChanged) {
            invalidateDraw()
        }
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        val p = coordinates.positionInRoot()
        if (p != positionInRoot) {
            positionInRoot = p
            invalidateDraw()
        }
    }

    override fun ContentDrawScope.draw() {
        val light = currentValueOf(LocalLightTheme)
        if (size != cachedSize || light != cachedLightTheme) {
            cachedSize = size
            cachedLightTheme = light
            path = Path().apply { addOutline(style.shape.createOutline(size, layoutDirection, this@draw)) }
            border =
                if (light) {
                    Brush.verticalGradient(listOf(Palette.BgTop.copy(alpha = 0.16f), Palette.BgTop.copy(alpha = 0.24f)))
                } else {
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = style.borderTopAlpha), Color.White.copy(alpha = style.borderBottomAlpha)),
                    )
                }
            gloss =
                Brush.verticalGradient(
                    0f to Color.White.copy(alpha = style.glossAlpha),
                    style.glossFraction to Color.Transparent,
                    endY = size.height,
                )
        }
        val backdrop = currentValueOf(LocalBackdrop)
        val fraction = focusedFraction().coerceIn(0f, 1f)
        val fillAlpha = style.fillAlpha + (style.focusedFillAlpha - style.fillAlpha) * fraction
        clipPath(path) {
            val image = backdrop?.blurred
            if (backdrop != null && image != null) {
                val d = backdrop.originInRoot - positionInRoot
                drawImage(
                    image,
                    dstOffset = IntOffset(d.x.roundToInt(), d.y.roundToInt()),
                    dstSize = backdrop.size,
                    filterQuality = FilterQuality.Low,
                )
            }
            drawRect((if (light) Color.White else Color.Black).copy(alpha = style.scrimAlpha))
            drawRect(style.tint.copy(alpha = fillAlpha))
            drawRect(gloss)
            drawRect(GrainTexture.brush, alpha = style.grainAlpha, blendMode = BlendMode.Overlay)
            // 描边只取路径内侧一半，避免与相邻组件重叠
            drawPath(path, border, style = Stroke(width = style.borderWidth.toPx() * 2))
        }
        drawContent()
    }
}

/** 进程内共享的 64×64 颗粒平铺纹理。 */
private object GrainTexture {
    private const val SIZE = 64

    val image: ImageBitmap by lazy {
        android.graphics.Bitmap
            .createBitmap(ImageFilters.grain(SIZE), SIZE, SIZE, android.graphics.Bitmap.Config.ARGB_8888)
            .asImageBitmap()
    }

    val brush: ShaderBrush by lazy { ShaderBrush(ImageShader(image, TileMode.Repeated, TileMode.Repeated)) }
}
