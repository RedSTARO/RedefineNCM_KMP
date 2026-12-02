package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.Image
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import coil3.compose.AsyncImage

/** One decorative image. Loading, missing, and failed art share the record's own printed sleeve. */
@Composable
internal fun HomePlaylistArtwork(
    item: HomePlaylist,
    modifier: Modifier,
    shape: Shape,
    onImageLoaded: ((coil3.Image) -> Unit)? = null,
) {
    val seed = item.id.hashCode() and Int.MAX_VALUE
    val scheme = MaterialTheme.colorScheme
    val (paper, ink) = when ((seed / 3) % 4) {
        0 -> scheme.secondaryContainer to scheme.onSecondaryContainer
        1 -> scheme.inverseSurface to scheme.inverseOnSurface
        2 -> scheme.surfaceContainerHighest to scheme.onSurfaceVariant
        else -> scheme.tertiaryContainer to scheme.onTertiaryContainer
    }
    val sleeve = remember(seed, paper, ink) { PrintedSleeve(seed % 3, paper, ink) }
    if (item.cover.isBlank()) {
        Image(sleeve, contentDescription = null, modifier = modifier.clip(shape), contentScale = ContentScale.Crop)
    } else {
        AsyncImage(
            model = item.cover,
            contentDescription = null,
            modifier = modifier.clip(shape),
            contentScale = ContentScale.Crop,
            placeholder = sleeve,
            error = sleeve,
            onSuccess = onImageLoaded?.let { loaded -> { state -> loaded(state.result.image) } },
        )
    }
}

/** Two-ink sleeve studies: folded paper, an architectural arch, or offset letterpress bars. */
private class PrintedSleeve(private val design: Int, private val paper: Color, ink: Color) : Painter() {
    override val intrinsicSize: Size get() = Size.Unspecified
    private val middle = lerp(paper, ink, 0.35f)
    private val solid = lerp(paper, ink, 0.79f)

    override fun DrawScope.onDraw() {
        drawRect(paper)
        val w = size.width
        val h = size.height
        when (design) {
            0 -> {
                // Offset broad diagonal bands leave generous unprinted corners.
                drawLine(middle, Offset(-w * 0.18f, h * 0.76f), Offset(w * 0.76f, -h * 0.18f), w * 0.29f)
                drawLine(solid, Offset(w * 0.18f, h * 1.16f), Offset(w * 1.16f, h * 0.18f), w * 0.40f)
            }
            1 -> {
                drawCircle(middle, w * 0.41f, Offset(w * 0.69f, h * 0.31f))
                drawCircle(solid, w * 0.29f, Offset(w * 0.40f, h * 0.64f))
                drawRect(solid, Offset(w * 0.11f, h * 0.64f), Size(w * 0.58f, h * 0.36f))
                drawRect(paper, Offset(w * 0.35f, h * 0.64f), Size(w * 0.10f, h * 0.36f))
            }
            else -> {
                repeat(5) { i ->
                    val top = h * (0.13f + i * 0.11f)
                    drawRect(
                        if (i % 2 == 0) solid else middle,
                        topLeft = Offset(w * (i * 0.18f - 0.03f), top),
                        size = Size(w * 0.14f, h * 0.63f),
                    )
                }
            }
        }
    }
}
