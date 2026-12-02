package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.carousel.CarouselDefaults
import androidx.compose.material3.carousel.HorizontalMultiBrowseCarousel
import androidx.compose.material3.carousel.rememberCarouselState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.getPlatform
import com.leejlredstar.redefinencm.kmp.i18n.compactCount
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveCacheHint
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLayout
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLoadingState
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveSectionTitle
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveStatePanel
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveStateTone
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalReducedMotion

private val GalleryGap = 8.dp

/** A rack of numbered sleeves. Material supplies the moving apertures; the plates own their ink. */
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
        // One record (or a short list on a wide pane) doesn't need misleading narrow spines.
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
                        // Leave two pixels' worth of room at mdpi for inward rounding at both mask edges.
                        itemSpacing = GalleryGap, minSmallItemWidth = 50.dp, maxSmallItemWidth = 56.dp,
                        flingBehavior = CarouselDefaults.multiBrowseFlingBehavior(carousel,
                            snapAnimationSpec = MaterialTheme.motionScheme.defaultSpatialSpec()),
                    ) { index ->
                        val item = playlists[index]
                        val drawInfo = carouselItemDrawInfo
                        DisposableEffect(navigation, index, drawInfo) {
                            navigation.observe(index, drawInfo)
                            onDispose { navigation.forget(index) }
                        }
                        HomeGalleryPlate(item, index, this, height, onClick = { onOpenPlaylist(item.id) })
                    }
                } else {
                    LazyRow(state = still, modifier = rail, horizontalArrangement = Arrangement.spacedBy(GalleryGap)) {
                        itemsIndexed(playlists, key = { _, item -> item.id }) { index, item ->
                            HomeGalleryPlate(item, index, null, height, onClick = { onOpenPlaylist(item.id) },
                                modifier = Modifier.width(preferred))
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

internal fun homeGalleryPlateHeight(preferred: Dp, fontScale: Float): Dp =
    preferred * 0.7f + 68.dp + 56.dp * (fontScale - 1f).coerceAtLeast(0f)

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
        FilledTonalButton(
            onClick = viewAll, modifier = Modifier.semantics { contentDescription = viewAllLabel; stateDescription = collectionSize },
            shapes = ButtonDefaults.shapes(), contentPadding = PaddingValues(horizontal = 14.dp),
            colors = ButtonDefaults.filledTonalButtonColors(containerColor = scheme.surfaceContainerHigh, contentColor = scheme.onSurface),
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
                        leadingContent = { HomePlaylistArtwork(item, Modifier.size(48.dp), MaterialTheme.shapes.medium) },
                        supportingContent = item.playCountLabel?.let { count -> { Text(count) } },
                    ) { Text(item.displayName, style = MaterialTheme.typography.titleMedium) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(strings.close) } },
    )
}
