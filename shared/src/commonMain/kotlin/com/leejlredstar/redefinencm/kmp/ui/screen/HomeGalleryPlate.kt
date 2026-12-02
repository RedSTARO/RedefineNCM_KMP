package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.carousel.CarouselItemDrawInfo
import androidx.compose.material3.carousel.CarouselItemScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.ui.component.rememberPressMorphProgress
import com.leejlredstar.redefinencm.kmp.ui.theme.ContentAccentPalette
import com.leejlredstar.redefinencm.kmp.ui.theme.rememberArtworkAccent
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** A record-store index card: one uninterrupted print, with its catalogue slip attached below. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeGalleryPlate(
    item: HomePlaylist,
    index: Int,
    mask: CarouselItemScope?,
    height: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) = key(item.id) {
    val title = item.displayName
    val plays = item.playCountLabel
    val number = remember(index) { (index + 1).toString().padStart(2, '0') }
    val label = if (plays == null) title else "$title\n$plays"
    val scheme = MaterialTheme.colorScheme
    val accent = rememberArtworkAccent(item.cover, fallback = scheme.secondaryContainer)
    val info = mask?.carouselItemDrawInfo
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val press = rememberPressMorphProgress(interaction)
    val frame = remember(press) { PlateOutline(if (mask != null) press else null) }
    val silhouette = mask?.rememberMaskShape(frame) ?: frame
    Box(modifier.fillMaxWidth().height(height).clip(silhouette)) {
        // This request always sees the full page, never the changing width of the paper slip.
        // Material moves its window over the same image (and the same in-flight Coil decode).
        HomePlaylistArtwork(item, Modifier.matchParentSize(), RectangleShape, accent.extract)

        // Visible small keylines are already touch-sized. The tiny anchors travelling out of the
        // viewport must not acquire invisible 48dp-wide targets over the neighbouring records.
        val hostConfig = LocalViewConfiguration.current
        val exactTarget = remember(hostConfig) {
            object : ViewConfiguration by hostConfig { override val minimumTouchTargetSize = DpSize.Zero }
        }
        CompositionLocalProvider(LocalViewConfiguration provides exactTarget, LocalContentColor provides accent.palette.onQuietContainer) {
            Box(
                Modifier.matchParentSize().inGalleryMask(info).homeControl().clip(frame)
                    .then(if (focused) Modifier.border(3.dp, scheme.primary, frame) else Modifier)
                    .clickable(interactionSource = interaction, role = Role.Button, onClick = onClick)
                    .semantics { contentDescription = label; collectionItemInfo = CollectionItemInfo(0, 1, index, 1) },
            ) {
                IndexSlip(title, plays, number, info, accent.palette, Modifier.matchParentSize().clearAndSetSemantics {})
            }
        }
    }
}

/** The public mask is in *physical item-local* pixels. A clip on a full-width clickable alone
 * does not give it these measured semantic bounds. Read it in placement, where Material publishes
 * it, and place the control absolutely (not mirrored again in RTL). */
@OptIn(ExperimentalMaterial3Api::class)
private fun Modifier.inGalleryMask(info: CarouselItemDrawInfo?): Modifier = if (info == null) this else layout { child, constraints ->
    val width = constraints.maxWidth
    val height = constraints.maxHeight
    layout(width, height) {
        val rect = info.maskRect
        val left = ceil(rect.left).toInt().coerceIn(0, width)
        val right = floor(rect.right).toInt().coerceIn(left, width)
        val top = ceil(rect.top).toInt().coerceIn(0, height)
        val bottom = floor(rect.bottom).toInt().coerceIn(top, height)
        if (right > left && bottom > top) {
            child.measure(Constraints.fixed(right - left, bottom - top)).place(left, top)
        }
    }
}

/** The cover and the target share this local outline, from a rounded sleeve to a capsule. */
private class PlateOutline(private val press: State<Float>?) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val cap = size.minDimension / 2f
        val narrow = (1f - (size.width - 56.dp.toPx()) / 48.dp.toPx()).coerceIn(0f, 1f)
        val wideRadius = minOf(cap, 28.dp.toPx())
        val resting = wideRadius + (cap - wideRadius) * narrow
        val radius = resting * (1f - 0.28f * (press?.value ?: 0f).coerceIn(0f, 1f))
        Outline.Rounded(RoundRect(Rect(Offset.Zero, size), CornerRadius(radius)))
    }
}

/** Measure only the type the current window can actually hold. All three sizes are real Text,
 * not a full-width caption clipped by an animated layer. The complete accessible label is above. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun IndexSlip(
    title: String,
    plays: String?,
    number: String,
    info: CarouselItemDrawInfo?,
    palette: ContentAccentPalette,
    modifier: Modifier,
) {
    val type = MaterialTheme.typography
    val numberStyle = type.labelLargeEmphasized.copy(fontFeatureSettings = "tnum")
    val titleStyle = type.titleMediumEmphasized
    Layout(modifier = modifier, content = {
        Spacer(Modifier.background(palette.quietContainer))
        Text(number, color = palette.onQuietContainer, style = numberStyle, maxLines = 1, softWrap = false)
        Text(title, color = palette.onQuietContainer, style = titleStyle, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.background(palette.onQuietContainer.copy(alpha = 0.26f)))
        if (plays != null) Text(plays, color = lerp(palette.secondaryOnQuietContainer, palette.onQuietContainer, 0.3f),
            style = type.labelMedium, maxLines = 1, softWrap = false)
    }) { children, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val full = info?.maxSize?.takeIf { it > 0f } ?: w.toFloat()
        val inset = 16.dp.roundToPx()
        val widthForTitle = (w - 2 * inset).coerceAtLeast(0)
        val showTitle = w > 56.dp.roundToPx() && widthForTitle >= titleStyle.fontSize.toPx() * 2.65f
        val expanded = showTitle && w >= full * 0.8f
        val gap = 2.dp.roundToPx()
        val padTop = 8.dp.roundToPx()
        val padBottom = 12.dp.roundToPx()
        val titleBox = if (showTitle) children[2].measure(Constraints.fixedWidth(widthForTitle))
            .takeIf { it.height + padTop + padBottom <= h } else null
        // Either print a complete number/count or leave it off. A narrower title never shares
        // its horizontal budget with metadata, and large type may use a second metadata line.
        val stamp = if (expanded || titleBox == null) children[1].measure(Constraints())
            .takeIf { it.width + 8.dp.roundToPx() <= w } else null
        val count = if (expanded) children.getOrNull(4)?.measure(Constraints())
            ?.takeIf { it.width <= widthForTitle } else null
        val stampWidth = stamp?.width ?: 0
        val stampHeight = stamp?.height ?: 0
        val countWidth = count?.width ?: 0
        val rowHeight = maxOf(stampHeight, count?.height ?: 0)
        val separate = count != null && stamp != null && countWidth + stampWidth + 12.dp.roundToPx() > widthForTitle
        val metaHeight = if (separate) stampHeight + gap + count.height else rowHeight
        val titleHeight = titleBox?.height ?: 0
        val withMeta = expanded && titleBox != null && padTop + metaHeight + gap + titleHeight + padBottom <= h
        val slipHeight = when {
            withMeta -> padTop + metaHeight + gap + titleHeight + padBottom
            titleBox != null -> maxOf(42.dp.roundToPx(), padTop + titleHeight + padBottom)
            else -> maxOf(44.dp.roundToPx(), stampHeight + 2 * padBottom)
        }.coerceAtMost(h)
        val slipTop = h - slipHeight
        val paper = children[0].measure(Constraints.fixed(w, slipHeight))
        val ruleSpace = widthForTitle - stampWidth - countWidth - 16.dp.roundToPx()
        val rule = if (withMeta && !separate && ruleSpace >= 12.dp.roundToPx()) {
            children[3].measure(Constraints.fixed(ruleSpace, 1.dp.roundToPx().coerceAtLeast(1)))
        } else null
        layout(w, h) {
            paper.place(0, slipTop)
            if (titleBox != null) {
                titleBox.placeRelative(inset, h - padBottom - titleHeight)
                if (withMeta) {
                    val y = slipTop + padTop
                    stamp?.placeRelative(inset, y + if (separate) 0 else (rowHeight - stampHeight) / 2)
                    count?.placeRelative(
                        if (separate) inset else w - inset - countWidth,
                        y + if (separate) stampHeight + gap else (rowHeight - count.height) / 2,
                    )
                    rule?.placeRelative(inset + stampWidth + 8.dp.roundToPx(), y + rowHeight / 2)
                }
            } else if (stamp != null && stampHeight + 8.dp.roundToPx() <= slipHeight) {
                stamp.place((w - stampWidth) / 2, slipTop + (slipHeight - stampHeight) / 2)
            }
        }
    }
}
