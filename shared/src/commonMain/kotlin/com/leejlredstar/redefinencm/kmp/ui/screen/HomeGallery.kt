package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.carousel.CarouselDefaults
import androidx.compose.material3.carousel.CarouselItemDrawInfo
import androidx.compose.material3.carousel.CarouselItemScope
import androidx.compose.material3.carousel.HorizontalMultiBrowseCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.getPlatform
import com.leejlredstar.redefinencm.kmp.i18n.compactCount
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveArtwork
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveCacheHint
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLayout
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLoadingState
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveSectionTitle
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveStatePanel
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveStateTone
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalReducedMotion
import kotlin.math.ceil
import kotlin.math.floor

private val GalleryGap = 8.dp

/** The gallery silhouette: the Material arch, with the printed foot's corners lightly eased. */
private val GalleryCardFrame = RoundedCornerShape(
    topStart = CornerSize(50),
    topEnd = CornerSize(50),
    bottomStart = CornerSize(18.dp),
    bottomEnd = CornerSize(18.dp),
)
private val GalleryLabelInset = 14.dp

/** Where a caption stops fitting: below this the item is a cover-only peek, as Material intends. */
private val GalleryCaptionMinWidth = 72.dp
private val GalleryPlayCountMinWidth = 120.dp

/**
 * The Recommended Playlists gallery.
 *
 * A Material multi-browse carousel of arched sleeves: one focal cover per keyline, the
 * neighbours narrowing into peeks. Item text is optional and adapts to the item's current
 * keyline (Material's own carousel guidance), so a peek stays pure artwork while the open sleeve
 * carries its title and play count on a scrim. The whole gallery is a list of covers first;
 * labels never live on a separate paper strip below the artwork.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomePlaylists(
    items: List<HomePlaylist>,
    isLoading: Boolean,
    isFromCache: Boolean,
    isRefreshing: Boolean,
    errorMessage: String?,
    onRetry: () -> Unit,
    onOpenPlaylist: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val playlists = remember(items) { openableHomePlaylists(items) }
    val count = playlists.size
    val hasItems = count > 0
    var showAll by rememberSaveable(hasItems) { mutableStateOf(false) }
    val carousel = rememberCarouselState { count }
    val still = rememberLazyListState()
    val title = strings.recommendedPlaylists
    val foreground = Modifier.homeControl()

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val preferred = homeGalleryPreferredWidth(maxWidth, scale)
        val height = homeGalleryPlateHeight(preferred, scale)
        val crowded = count > 1 && preferred * count + GalleryGap * (count - 1) > maxWidth
        // One record (or a short list on a wide pane) doesn't need misleading narrow peeks.
        val morph = crowded && maxWidth >= 96.dp && !LocalReducedMotion.current
        val navigation = rememberGalleryNavigation(carousel, still, count, morph)
        val showArrows = crowded && !getPlatform().isMobile && maxWidth >= 520.dp * scale
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GalleryGap)) {
            ExpressiveSectionTitle(
                text = title,
                modifier = foreground,
                action = if (!hasItems) null else {
                    { GalleryActions(count, if (showArrows) navigation else null) { showAll = true } }
                },
            )
            if (isFromCache) ExpressiveCacheHint(isRefreshing, foreground)
            if (hasItems && preferred > 0.dp) {
                // The page already owns the horizontal gutters and the section spacing. Use the
                // whole pane for keylines. Its width is frequently not the width of the window.
                val rail = Modifier.fillMaxWidth().height(height).testTag("home-playlist-gallery").focusGroup()
                    .galleryWheel(navigation).semantics { collectionInfo = CollectionInfo(1, count) }
                if (morph) {
                    HorizontalMultiBrowseCarousel(
                        state = carousel, modifier = rail, preferredItemWidth = preferred,
                        itemSpacing = GalleryGap, minSmallItemWidth = 50.dp, maxSmallItemWidth = 56.dp,
                        flingBehavior = CarouselDefaults.multiBrowseFlingBehavior(
                            carousel,
                            snapAnimationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
                        ),
                    ) { index ->
                        val item = playlists[index]
                        val drawInfo = carouselItemDrawInfo
                        DisposableEffect(navigation, index, drawInfo) {
                            navigation.observe(index, drawInfo)
                            onDispose { navigation.forget(index) }
                        }
                        HomeGalleryCard(item, index, this, height, onClick = { onOpenPlaylist(item.id) })
                    }
                } else {
                    LazyRow(state = still, modifier = rail, horizontalArrangement = Arrangement.spacedBy(GalleryGap)) {
                        itemsIndexed(playlists, key = { _, item -> item.id }) { index, item ->
                            HomeGalleryCard(
                                item, index, null, height, onClick = { onOpenPlaylist(item.id) },
                                modifier = Modifier.width(preferred),
                            )
                        }
                    }
                }
            }
            when {
                hasItems && !errorMessage.isNullOrBlank() && !isRefreshing -> HomeRefreshFailure(errorMessage, onRetry)
                !hasItems && errorMessage != null -> ExpressiveStatePanel(
                    title = strings.sectionLoadFailed(title),
                    message = errorMessage,
                    icon = AppIcons.Refresh,
                    tone = ExpressiveStateTone.Error,
                    actionLabel = strings.retry,
                    onAction = onRetry,
                    modifier = foreground,
                )
                !hasItems && isLoading -> {
                    val label = strings.sectionLoading(title)
                    if (LocalReducedMotion.current) {
                        Text(
                            label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface,
                            modifier = foreground.semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    } else {
                        ExpressiveLoadingState(label, foreground)
                    }
                }
                !hasItems -> ExpressiveStatePanel(
                    title = strings.sectionEmpty(title),
                    message = strings.sectionEmptyTapReload,
                    icon = AppIcons.QueueMusic,
                    actionLabel = strings.reload,
                    onAction = onRetry,
                    modifier = foreground,
                )
            }
        }
    }
    if (hasItems && showAll) {
        RecommendedPlaylistsDialog(playlists, onDismiss = { showAll = false }) { id ->
            showAll = false
            onOpenPlaylist(id)
        }
    }
}

/**
 * One cover in the gallery.
 *
 * The image fills the item's *maximum* keyline, so Material's moving aperture reveals the same
 * cover instead of resizing a second picture. The clickable target is the aperture itself, not
 * the full focal width; invisible 48 dp extensions would land on the neighbouring cover.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeGalleryCard(
    item: HomePlaylist,
    index: Int,
    mask: CarouselItemScope?,
    height: Dp,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) = key(item.id) {
    val title = item.displayName
    val plays = item.playCountLabel
    val description = if (plays == null) title else "$title\n$plays"
    val scheme = MaterialTheme.colorScheme
    val info = mask?.carouselItemDrawInfo
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    // An M3 arched sleeve: a semicircular top, a flat printed foot. The dome is half the
    // *width*, so it stays an arch while a peek narrows instead of stretching into a capsule.
    val frame = GalleryCardFrame
    val silhouette = mask?.rememberMaskShape(frame) ?: frame
    // Visible keylines are already touch-sized. The tiny peeks travelling out of the viewport
    // must not acquire invisible 48 dp-wide targets over the neighbouring sleeves.
    val hostConfig = LocalViewConfiguration.current
    val exactTarget = remember(hostConfig) {
        object : ViewConfiguration by hostConfig { override val minimumTouchTargetSize = DpSize.Zero }
    }
    Box(modifier.fillMaxWidth().height(height).clip(silhouette)) {
        ExpressiveArtwork(
            model = item.cover.takeIf(String::isNotBlank),
            contentDescription = null,
            modifier = Modifier.matchParentSize(),
            shape = RectangleShape,
            containerColor = scheme.surfaceContainerHighest,
            contentColor = scheme.onSurfaceVariant,
            placeholderIcon = AppIcons.QueueMusic,
            placeholderIconSize = 32.dp,
        )
        // A scrim, not a colour plate. It preserves the artwork's own colours and keeps the
        // adaptive white label readable on any cover, light or dark.
        Box(Modifier.matchParentSize().background(GalleryScrim))
        CompositionLocalProvider(LocalViewConfiguration provides exactTarget) {
            Box(
                Modifier.matchParentSize().inGalleryAperture(info).homeControl().clip(frame)
                    .then(if (focused) Modifier.border(3.dp, scheme.primary, frame) else Modifier)
                    .clickable(interactionSource = interaction, role = Role.Button, onClick = onClick)
                    .semantics {
                        contentDescription = description
                        collectionItemInfo = CollectionItemInfo(0, 1, index, 1)
                    },
            ) {
                GalleryCaption(title, plays, Modifier.matchParentSize().clearAndSetSemantics {})
            }
        }
    }
}

/**
 * The public mask is in *physical item-local* pixels. A clip on a full-width clickable alone does
 * not give it these measured semantic bounds. Read it in placement, where Material publishes it,
 * and place the control absolutely (not mirrored again in RTL).
 */
@OptIn(ExperimentalMaterial3Api::class)
private fun Modifier.inGalleryAperture(info: CarouselItemDrawInfo?): Modifier = if (info == null) this else layout { child, constraints ->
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

/**
 * The caption adapts in the measure pass, not by recomposing every scroll frame: a peek measures
 * nothing, a medium item shows its title, and only a fully open sleeve has room for the count.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GalleryCaption(title: String, plays: String?, modifier: Modifier) {
    val type = MaterialTheme.typography
    Layout(
        modifier = modifier,
        content = {
            Text(
                text = title,
                color = Color.White,
                style = type.titleMediumEmphasized,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = plays.orEmpty(),
                color = Color.White.copy(alpha = 0.90f),
                style = type.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        },
    ) { children, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val inset = GalleryLabelInset.roundToPx()
        val available = (width - 2 * inset).coerceAtLeast(0)
        val titleBox = if (available >= GalleryCaptionMinWidth.roundToPx()) {
            children[0].measure(Constraints(maxWidth = available))
        } else null
        val countBox = if (titleBox != null && plays != null && available >= GalleryPlayCountMinWidth.roundToPx()) {
            children[1].measure(Constraints(maxWidth = available))
        } else null
        layout(width, height) {
            if (titleBox == null) return@layout
            var bottom = height - inset
            if (countBox != null) {
                bottom -= countBox.height
                countBox.place(inset, bottom)
                bottom -= 2.dp.roundToPx()
            }
            titleBox.place(inset, (bottom - titleBox.height).coerceAtLeast(0))
        }
    }
}

/** Measure whether the title has any text line the aperture can actually show. */
/**
 * Text over media needs a measured scrim, not a decorative fade: white at 16 sp must stay
 * legible on a white cover. The caption sits in the lower half, so the scrim is dark there and
 * clear above it, where only artwork should show.
 */
private val GalleryScrim = Brush.verticalGradient(
    0f to Color.Transparent,
    0.50f to Color.Transparent,
    0.62f to Color.Black.copy(alpha = 0.66f),
    1f to Color.Black.copy(alpha = 0.92f),
)

/** When content is still usable, explain the failed refresh without replacing the collection. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HomeRefreshFailure(message: String, onRetry: () -> Unit) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().homeControl(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        TextButton(onClick = onRetry) { Text(strings.retry) }
    }
}

/** A preferred *focal* keyline, not a fixed card width. These dimensions are product choices. */
internal fun homeGalleryPreferredWidth(available: Dp, fontScale: Float = 1f): Dp {
    val base = (available * 0.52f).coerceIn(164.dp, 216.dp)
    return minOf(base * fontScale.coerceIn(1f, 1.5f), available.coerceAtLeast(0.dp))
}

/** The gallery is artwork first; type growth needs a little more height, not a second paper strip. */
internal fun homeGalleryPlateHeight(preferred: Dp, fontScale: Float): Dp =
    preferred * 1.12f + 32.dp * (fontScale - 1f).coerceAtLeast(0f)

internal fun openableHomePlaylists(items: List<HomePlaylist>): List<HomePlaylist> =
    items.asSequence().filter { it.id > 0L }.distinctBy { it.id }.toList()

internal val HomePlaylist.displayName: String get() = name.ifBlank { strings.untitledPlaylist }
internal val HomePlaylist.playCountLabel: String? get() = plays.takeIf { it > 0L }?.let { strings.playlistPlays(compactCount(it)) }

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun GalleryActions(count: Int, navigation: GalleryNavigation?, viewAll: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val viewAllLabel = strings.viewAllRecommendedPlaylists
    val collectionSize = strings.localPlaylistCount(count)
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        if (navigation != null) {
            val colors = IconButtonDefaults.filledTonalIconButtonColors(
                containerColor = scheme.surfaceContainer, contentColor = scheme.onSurfaceVariant,
                disabledContainerColor = scheme.surfaceContainerLow, disabledContentColor = scheme.onSurface.copy(alpha = 0.38f),
            )
            val shapes = IconButtonDefaults.shapes(
                shape = IconButtonDefaults.smallSquareShape, pressedShape = IconButtonDefaults.smallPressedShape,
            )
            FilledTonalIconButton(onClick = { navigation.step(-1) }, enabled = navigation.canBack, shapes = shapes, colors = colors) {
                Icon(AppIcons.KeyboardArrowLeft, strings.carouselScrollBack)
            }
            FilledTonalIconButton(onClick = { navigation.step(1) }, enabled = navigation.canForward, shapes = shapes, colors = colors) {
                Icon(AppIcons.KeyboardArrowRight, strings.carouselScrollForward)
            }
        }
        TextButton(
            onClick = viewAll, modifier = Modifier.semantics { contentDescription = viewAllLabel; stateDescription = collectionSize },
            shapes = ButtonDefaults.shapes(), contentPadding = PaddingValues(horizontal = 12.dp),
        ) {
            Text(strings.homeGalleryViewAll(count), modifier = Modifier.clearAndSetSemantics {})
            Icon(AppIcons.KeyboardArrowRight, null, modifier = Modifier.size(18.dp))
        }
    }
}

/** The same records in a vertical list, including the full title with large accessibility text. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun RecommendedPlaylistsDialog(items: List<HomePlaylist>, onDismiss: () -> Unit, onSelect: (Long) -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.recommendedPlaylists, modifier = Modifier.semantics { heading() }) },
        text = {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(ExpressiveLayout.ConnectedItemGap)) {
                itemsIndexed(items, key = { _, item -> item.id }) { index, item ->
                    SegmentedListItem(
                        onClick = { onSelect(item.id) }, shapes = ListItemDefaults.segmentedShapes(index, items.size),
                        colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        leadingContent = {
                            ExpressiveArtwork(
                                model = item.cover.takeIf(String::isNotBlank),
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                shape = MaterialTheme.shapes.medium,
                                placeholderIcon = AppIcons.QueueMusic,
                            )
                        },
                        supportingContent = item.playCountLabel?.let { count -> { Text(count) } },
                    ) { Text(item.displayName, style = MaterialTheme.typography.titleMedium) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(strings.close) } },
    )
}
