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
internal data class AmllBackdropColors(val floor: List<Color>, val light: Color) {
    fun blendTo(to: AmllBackdropColors, fraction: Float): AmllBackdropColors = AmllBackdropColors(
        floor = floor.zip(to.floor) { a, b -> blendAmllBackdropColor(a, b, fraction) },
        light = blendAmllBackdropColor(light, to.light, fraction),
    )
}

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
        val (floor, shade) = from.blendTo(to, fraction)
        val background = Brush.linearGradient(floor, end = Offset(size.width, size.height))
        val radius = (size.width * 0.56f).coerceAtLeast(1f)
        val stretch = (size.height * 0.74f).coerceAtLeast(1f) / radius
        val light = if (shade.alpha > 0f) Brush.radialGradient(
            0f to shade,
            0.45f to shade.copy(alpha = shade.alpha * 0.65f),
            1f to shade.copy(alpha = 0f),
            center = Offset.Zero,
            radius = radius,
        ) else null
        onDrawBehind {
            drawRect(background)
            if (light != null) {
                // Keep the light inside the frame rather than moving the tails of several
                // offscreen washes. Only a canvas transform changes on animation frames.
                val center = amllBackdropLightCenter(phase.value, size)
                clipRect {
                    translate(center.x, center.y) {
                        scale(scaleX = 1f, scaleY = stretch, pivot = Offset.Zero) {
                            drawCircle(light, radius, center = Offset.Zero)
                        }
                    }
                }
            }
        }
    })
}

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
            from = from.blendTo(to, fraction)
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

internal fun amllBackdropLightCenter(cycle: Float, size: Size): Offset {
    val angle = 2 * PI * cycle
    return Offset(
        x = size.width * (0.5f - 0.30f * cos(angle).toFloat()),
        y = size.height * (0.5f + 0.22f * sin(angle).toFloat()),
    )
}
