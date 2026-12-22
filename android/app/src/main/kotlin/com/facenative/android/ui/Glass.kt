package com.facenative.android.ui

import android.app.UiModeManager
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/** What sits behind the floating controls, kept as a layer so that glass can bend and blur it. */
class Backdrop(internal val layer: GraphicsLayer) {
    internal var origin by mutableStateOf(Offset.Zero)
}

/** Null where nothing is recorded; glass then falls back to a solid material. */
val LocalBackdrop = staticCompositionLocalOf<Backdrop?> { null }

@Composable
fun rememberBackdrop(): Backdrop {
    val layer = rememberGraphicsLayer()
    return remember(layer) { Backdrop(layer) }
}

/**
 * Records this content for [glass] to sample. Put it before the content's background, and keep the
 * glass itself outside: glass cannot sample other glass.
 */
fun Modifier.backdropSource(backdrop: Backdrop): Modifier = this
    .onGloballyPositioned { backdrop.origin = it.positionInRoot() }
    .drawWithContent {
        backdrop.layer.record { this@drawWithContent.drawContent() }
        drawLayer(backdrop.layer)
    }

// Bends the backdrop towards the middle near the rim, as the edge of a thick lens does.
private const val LENS = """
uniform shader content;
uniform float2 size;
uniform float pad;
uniform float radius;
uniform float depth;
uniform float amount;

float edge(float2 p) {
    float2 q = abs(p) - size * 0.5 + radius;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - radius;
}

half4 main(float2 c) {
    float2 p = c - pad - size * 0.5;
    float d = edge(p);
    if (d > 0.0 || -d > depth) return content.eval(c);
    float t = 1.0 + d / depth;
    float bend = 1.0 - sqrt(max(0.0, 1.0 - t * t));
    float2 n = float2(edge(p + float2(1.0, 0.0)) - edge(p - float2(1.0, 0.0)),
                      edge(p + float2(0.0, 1.0)) - edge(p - float2(0.0, 1.0)));
    n = n / max(length(n), 0.001);
    return content.eval(c - n * bend * amount);
}
"""

private fun lens(size: Size, pad: Float, radius: Float, density: Float): RenderEffect {
    val blur = 7f * density
    val vivid = RenderEffect.createColorFilterEffect(
        ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.5f) })
    )
    val soft = RenderEffect.createBlurEffect(blur, blur, vivid, Shader.TileMode.CLAMP)
    val shader = RuntimeShader(LENS).apply {
        setFloatUniform("size", size.width, size.height)
        setFloatUniform("pad", pad)
        setFloatUniform("radius", radius)
        setFloatUniform("depth", minOf(radius, 16f * density))
        setFloatUniform("amount", 20f * density)
    }
    return RenderEffect.createChainEffect(RenderEffect.createRuntimeShaderEffect(shader, "content"), soft)
}

@Composable
private fun highContrast(): Boolean {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
    val modes = LocalContext.current.getSystemService(UiModeManager::class.java)
    return modes != null && modes.contrast >= 0.5f
}

/** Liquid Glass for bars and floating controls. [tint] is for the one primary action on a screen. */
@Composable
fun Modifier.glass(shape: CornerBasedShape = CircleShape, tint: Color = Color.Unspecified): Modifier {
    val colors = LocalFnColors.current
    val tinted = tint != Color.Unspecified
    if (highContrast()) {
        return this
            .clip(shape)
            .drawWithContent {
                drawRect(if (tinted) tint else if (colors.dark) Color.Black else Color.White)
                drawContent()
            }
            .border(1.5.dp, colors.label, shape)
    }
    val backdrop = LocalBackdrop.current
    val layer = rememberGraphicsLayer()
    var at by remember { mutableStateOf(Offset.Zero) }
    // The effect only depends on the size, so scrolling never rebuilds a shader.
    val effect = remember { arrayOfNulls<Size>(1) }
    val fill = when {
        tinted -> tint.copy(alpha = 0.86f)
        backdrop == null -> colors.glassTint.copy(alpha = 0.92f)
        else -> colors.glassTint
    }
    return this
        .shadow(
            elevation = 12.dp,
            shape = shape,
            clip = false,
            ambientColor = Color.Black.copy(alpha = 0.5f),
            spotColor = Color.Black.copy(alpha = 0.5f)
        )
        .onGloballyPositioned { at = it.positionInRoot() }
        .clip(shape)
        .drawWithContent {
            if (backdrop != null) {
                val pad = 28.dp.toPx()
                if (effect[0] != size) {
                    val radius = shape.topStart.toPx(size, this).coerceAtMost(size.minDimension / 2)
                    layer.renderEffect = lens(size, pad, radius, density).asComposeRenderEffect()
                    effect[0] = size
                }
                val area = IntSize((size.width + 2 * pad).roundToInt(), (size.height + 2 * pad).roundToInt())
                val shift = backdrop.origin - at
                layer.record(size = area) {
                    translate(shift.x + pad, shift.y + pad) { drawLayer(backdrop.layer) }
                }
                translate(-pad, -pad) { drawLayer(layer) }
            }
            drawRect(fill)
            drawContent()
            val rim = if (colors.dark) 0.34f else 0.85f
            drawOutline(
                outline = shape.createOutline(size, layoutDirection, this),
                brush = Brush.linearGradient(
                    0f to Color.White.copy(alpha = rim),
                    0.45f to Color.White.copy(alpha = rim * 0.2f),
                    1f to Color.White.copy(alpha = rim * 0.6f)
                ),
                style = Stroke(1.5.dp.toPx())
            )
        }
}

/** A glass control that swells and brightens under the finger. */
@Composable
fun GlassButton(
    onClick: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    shape: CornerBasedShape = CircleShape,
    tint: Color = Color.Unspecified,
    enabled: Boolean = true,
    content: @Composable BoxScope.() -> Unit
) {
    val touches = remember { MutableInteractionSource() }
    val pressed by touches.collectIsPressedAsState()
    val press by animateFloatAsState(
        if (pressed) 1f else 0f,
        spring(dampingRatio = 0.6f, stiffness = 420f),
        label = "press"
    )
    Box(
        modifier = modifier
            .graphicsLayer {
                scaleX = 1f + 0.07f * press
                scaleY = 1f + 0.07f * press
            }
            .glass(shape, tint)
            .drawWithContent {
                drawContent()
                drawRect(Color.White, alpha = (0.16f * press).coerceIn(0f, 1f))
            }
            .clickable(touches, indication = null, enabled = enabled, onClickLabel = label, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
        content = content
    )
}
