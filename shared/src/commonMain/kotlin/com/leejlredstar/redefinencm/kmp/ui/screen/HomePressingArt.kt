package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil3.Image
import coil3.compose.AsyncImagePainter
import coil3.compose.LocalPlatformContext
import coil3.compose.rememberAsyncImagePainter
import coil3.request.ImageRequest
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalReducedMotion
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

// Spot inks for this print, not application color roles.
internal val PressingSleeveInk = Color(0xFF431B53)
private val Paper = Color(0xFFFFEED3)
private val NightPaper = Color(0xFF947C84)
private val NightRibbon = Color(0xFF68546C)
private val Coral = Color(0xFFF87860)
private val Lilac = Color(0xFFD8B8EF)
private val Citron = Color(0xFFE8EF87)
private val Groove = Lilac.copy(alpha = 0.48f)

private const val Jacket = 136f
private const val PrintSide = 107f
private const val DiscX = 143f
private const val DiscY = 67f
private const val Radius = 64f
private const val Travel = 7f

/** A decorative record pressing. The primary action owns both input and semantics. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomePressingArt(
    cover: String?,
    interactionSource: InteractionSource,
    modifier: Modifier = Modifier,
    onImageLoaded: (Image) -> Unit = {},
) {
    val pull = if (LocalReducedMotion.current) null else key(interactionSource) {
        val held by interactionSource.collectIsPressedAsState()
        animateFloatAsState(
            targetValue = if (held) 1f else 0f,
            animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
            label = "recordPull",
        )
    }
    val impression = if (cover.isNullOrBlank()) null else key(cover) {
        val context = LocalPlatformContext.current
        // Decode for the printed square, not a full-resolution photograph or the entire banner.
        val pixels = with(LocalDensity.current) { 208.dp.roundToPx().coerceIn(1, 960) }
        val request = remember(context, pixels, cover) {
            ImageRequest.Builder(context).data(cover).size(pixels).build()
        }
        val painter = rememberAsyncImagePainter(
            model = request,
            contentScale = ContentScale.Crop,
            onSuccess = { onImageLoaded(it.result.image) },
        )
        val state by painter.state.collectAsState()
        (state as? AsyncImagePainter.State.Success)?.painter
    }

    // Change the surrounding stock, not the jacket's ink or the record label. Follow the app's
    // actual surface tone: its theme choice can differ from the operating system's.
    val night = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val stock = if (night) NightPaper else Paper
    val ribbon = if (night) NightRibbon else Lilac
    Canvas(modifier.fillMaxSize().clipToBounds()) {
        if (size.minDimension <= 0f) return@Canvas
        drawRect(stock)

        // Steeper on a square sheet; a long sheet opens up the margin on the left. Fit the union
        // of the rotated jacket and the *extended* disc, so a press never clips or refits the art.
        val banner = ((size.width / size.height - 1f) / 1.6f).coerceIn(0f, 1f)
        val tilt = 18f - 11f * banner
        val radians = tilt * PI / 180.0
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        val furthestX = DiscX + Travel + 2f // room for the spring's small overshoot
        val right = furthestX * c + DiscY * s + Radius
        val top = minOf(-Jacket * s, DiscY * c - furthestX * s - Radius)
        val height = Jacket * c - top
        val margin = size.minDimension * 0.065f
        val unit = minOf((size.width - 2f * margin) / right, (size.height - 2f * margin) / height)
        val x = margin + (size.width - 2f * margin - right * unit) * (0.5f + 0.23f * banner)
        val y = (size.height - height * unit) / 2f - top * unit

        // One broad pass of ink across the sheet. Its loose end disappears *inside* the packet,
        // rather than ending at an arbitrary window breakpoint or filling the paper with marks.
        withTransform({
            translate(0f, y + 62f * unit)
            scale((x + 75f * unit) / 100f, unit, pivot = Offset.Zero)
        }) { drawPath(Plates.wake, ribbon) }
        withTransform({
            translate(size.minDimension * 0.10f, size.minDimension * 0.13f)
            scale(unit, unit, pivot = Offset.Zero)
        }) { registerMark() }

        withTransform({
            translate(x, y)
            scale(unit, unit, pivot = Offset.Zero)
            rotate(-tilt, pivot = Offset.Zero)
        }) {
            translate(DiscX + Travel * (pull?.value ?: 0f), DiscY) { vinyl() }
            jacket(impression)
        }
    }
}

private fun DrawScope.registerMark() {
    drawCircle(Coral, radius = 4.4f, center = Offset(1.4f, -0.6f), style = Stroke(1.4f))
    drawLine(PressingSleeveInk, Offset(-7f, 0f), Offset(7f, 0f), strokeWidth = 1.1f)
    drawLine(PressingSleeveInk, Offset(0f, -7f), Offset(0f, 7f), strokeWidth = 1.1f)
}

private fun DrawScope.vinyl() {
    drawCircle(PressingSleeveInk, Radius, Offset.Zero)
    for (r in GrooveRadii) drawCircle(Groove, r, Offset.Zero, style = GrooveStroke)
    // Two short engraver's cuts catch the light; no simulated gloss or shading.
    cutArc(56f, -65f, 45f)
    cutArc(46f, 18f, 30f)
    drawCircle(Citron, 22f, Offset.Zero)
    drawArc(Coral, 64f, 180f, useCenter = true, topLeft = Offset(-22f, -22f), size = Size(44f, 44f))
    drawCircle(PressingSleeveInk, 3f, Offset.Zero)
    drawCircle(Paper, 1.4f, Offset.Zero)
}

private fun DrawScope.cutArc(r: Float, start: Float, sweep: Float) {
    drawArc(Lilac, start, sweep, useCenter = false, topLeft = Offset(-r, -r), size = Size(2f * r, 2f * r), style = GrooveStroke)
}

private val GrooveRadii = floatArrayOf(60f, 56f, 46f, 41f, 31f)
private val GrooveStroke = Stroke(1.15f)

private fun DrawScope.jacket(impression: Painter?) {
    drawPath(Plates.jacket, Coral)
    drawPath(Plates.jacket, PressingSleeveInk, style = Stroke(1.45f))
    drawLine(PressingSleeveInk, Offset(5f, 1f), Offset(5f, Jacket - 1f), strokeWidth = 0.9f)

    translate(13f, 10f) {
        clipRect(0f, 0f, PrintSide, PrintSide) {
            // The master engraving is a whole cover in its own right, including before a network
            // image resolves. Transparent areas of an impression still let the print through.
            drawRect(Lilac, topLeft = Offset.Zero, size = Size(PrintSide, PrintSide))
            drawCircle(Citron, 20.5f, Offset(30f, 30f))
            drawPath(Plates.wave, PressingSleeveInk)
            drawPath(Plates.channels, Paper, style = Stroke(1.9f))
            if (impression != null) drawImpression(impression)
        }
    }
    // A single color-control strip in the selvage, outside the impression.
    drawRect(PressingSleeveInk, Offset(13f, 124f), Size(8f, 4f))
    drawRect(Lilac, Offset(21f, 124f), Size(8f, 4f))
    drawRect(Citron, Offset(29f, 124f), Size(8f, 4f))
}

private fun DrawScope.drawImpression(painter: Painter) {
    val source = painter.intrinsicSize
    val print = if (source.isSpecified && source.width > 0f && source.height > 0f) {
        source * (PrintSide / source.minDimension)
    } else Size(PrintSide, PrintSide)
    translate((PrintSide - print.width) / 2f, (PrintSide - print.height) / 2f) {
        with(painter) { draw(print) }
    }
}

/** Original printing plates, in jacket units. Kept across draws; none are UI icons. */
private object Plates {
    val jacket = plate("M0 0 H136 V50 C136 55 126 57 126 68 C126 79 136 81 136 86 V136 H0 Z")
    val wake = plate(
        "M-6 -19 C10 -19 18 10 36 10 C54 10 62 -18 83 -19 C92 -20 99 -17 104 -12 " +
            "L104 9 C94 3 87 3 78 8 C61 18 54 37 34 37 C14 37 5 11 -6 11 Z",
    )
    val wave = plate(
        "M-8 72 C10 88 29 91 43 72 C55 55 55 34 72 18 C83 8 97 3 115 2 " +
            "L115 35 C98 31 87 37 80 52 C71 72 73 90 52 106 C34 120 8 118 -8 103 Z",
    )
    val channels = plate(
        "M-5 91 C15 103 38 100 53 79 C65 61 64 41 83 25 C93 17 105 15 114 16 " +
            "M59 86 C74 67 70 48 87 34 C95 27 105 25 114 26",
    )

    private fun plate(path: String): Path = PathParser().parsePathString(path).toPath()
}
