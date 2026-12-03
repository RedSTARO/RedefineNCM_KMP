package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.animate
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.leejlredstar.redefinencm.kmp.ui.component.TransitionVisual
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

@Immutable
internal data class AmllBackdropColors(val base: Color, val washes: List<Color>)

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AmllArtworkBackdrop(
    colors: AmllBackdropColors,
    animate: Boolean,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    outgoing: AmllBackdropColors? = null,
    incoming: AmllBackdropColors? = null,
    transition: TransitionVisual? = null,
) {
    val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val phase = rememberBackdropPhase(animate && !reducedMotion && lifecycleState.isAtLeast(Lifecycle.State.STARTED))
    val motion = MaterialTheme.motionScheme
    val fade = remember(motion) { motion.slowEffectsSpec<Float>() }
    val palette = remember { BackdropPaletteTransition(colors) }
    val blending = !reducedMotion && transition != null && incoming != null && outgoing != null
    LaunchedEffect(colors, reducedMotion, blending, fade) {
        palette.retarget(colors, snap = reducedMotion || blending, fade = fade)
    }
    Box(modifier.drawWithCache {
        val from = if (blending) checkNotNull(outgoing) else if (reducedMotion) colors else palette.from
        val to = if (blending) checkNotNull(incoming) else if (reducedMotion) colors else palette.to
        val fraction = if (blending) checkNotNull(transition).weight else palette.fraction
        val base = blendAmllBackdropColor(from.base, to.base, fraction)
        val washes = Washes.mapIndexedNotNull { index, wash ->
            val shade = blendAmllBackdropColor(from.washes[index], to.washes[index], fraction)
            if (shade.alpha == 0f) return@mapIndexedNotNull null
            val center = Offset(wash.x * size.width, wash.y * size.height)
            // Keep the reference circles on wide screens, then stretch them vertically on
            // tall phones so the bottom of the viewport receives the same color treatment.
            val brush = Brush.radialGradient(
                0f to shade,
                0.42f to shade.copy(alpha = shade.alpha * 0.76f),
                1f to shade.copy(alpha = 0f),
                center = center,
                radius = (wash.radius * size.width).coerceAtLeast(1f),
            )
            Triple(wash, center, brush)
        }
        val aspect = if (size.width > 0f) (size.height / size.width).coerceIn(0.72f, 2.5f) else 1f
        onDrawBehind {
            drawRect(base)
            // Read the clock in draw, not composition/cache construction: a drifting wash only
            // changes a canvas transform, not the shader, lyric layout or control island.
            val time = phase.value
            clipRect {
                for ((wash, center, brush) in washes) {
                    val offset = amllBackdropDrift(time, wash.phase, size)
                    translate(offset.x, offset.y) {
                        scale(scaleX = 1f, scaleY = aspect, pivot = center) {
                            drawRect(brush, size = size * 3f, topLeft = Offset(-size.width, -size.height))
                        }
                    }
                }
            }
        }
    })
}

private val Washes = listOf(
    Wash(0.06f, 0.00f, 0.78f, 0.0),
    Wash(0.13f, 0.83f, 0.71f, 1.7),
    Wash(0.94f, 0.15f, 0.74f, 3.4),
    Wash(0.71f, 0.86f, 0.55f, 4.8),
    Wash(0.42f, 0.40f, 0.50f, 5.6),
)

private data class Wash(val x: Float, val y: Float, val radius: Float, val phase: Double)

private class BackdropPaletteTransition(initial: AmllBackdropColors) {
    var from by mutableStateOf(initial)
        private set
    var to by mutableStateOf(initial)
        private set
    var fraction by mutableFloatStateOf(1f)
        private set

    suspend fun retarget(colors: AmllBackdropColors, snap: Boolean, fade: AnimationSpec<Float>) {
        if (snap) {
            from = colors
            to = colors
            fraction = 1f
        } else if (colors != to || fraction < 1f) {
            // A skip during a fade starts from the colors actually on screen.
            from = AmllBackdropColors(
                blendAmllBackdropColor(from.base, to.base, fraction),
                from.washes.zip(to.washes) { a, b -> blendAmllBackdropColor(a, b, fraction) },
            )
            to = colors
            fraction = 0f
            animate(0f, 1f, animationSpec = fade) { value, _ -> fraction = value.coerceIn(0f, 1f) }
        }
    }
}

internal fun blendAmllBackdropColor(from: Color, to: Color, fraction: Float): Color = when {
    // An absent swatch should fade in/out without passing through black.
    from.alpha == 0f -> to.copy(alpha = to.alpha * fraction)
    to.alpha == 0f -> from.copy(alpha = from.alpha * (1f - fraction))
    else -> lerp(from, to, fraction)
}

// The ambient orbit is app motion, not a Material transition token. Palette changes above
// still use the theme's slow effects spring.
private const val BackdropCycleNanos = 10_000_000_000f

@Composable
private fun rememberBackdropPhase(animate: Boolean): State<Float> {
    val phase = remember { mutableFloatStateOf(0f) }
    LaunchedEffect(animate) {
        if (!animate) return@LaunchedEffect
        var previous = withFrameNanos { it }
        while (true) {
            withFrameNanos { now ->
                phase.floatValue = advanceAmllBackdropPhase(phase.floatValue, now - previous)
                previous = now
            }
        }
    }
    return phase
}

internal fun advanceAmllBackdropPhase(phase: Float, frameDeltaNanos: Long): Float {
    // A stalled UI or hidden browser tab should not jump the colors on return.
    val elapsed = frameDeltaNanos.coerceIn(0L, 64_000_000L)
    return (phase + elapsed / BackdropCycleNanos) % 1f
}

internal fun amllBackdropDrift(cycle: Float, phase: Double, size: Size): Offset {
    val angle = 2 * PI * cycle + phase
    return Offset(
        x = size.width * 0.12f * (sin(angle) - sin(phase)).toFloat(),
        y = size.height * 0.14f * (cos(angle) - cos(phase)).toFloat(),
    )
}
