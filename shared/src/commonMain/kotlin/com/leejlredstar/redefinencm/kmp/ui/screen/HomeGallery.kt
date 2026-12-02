package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.text.style.TextOverflow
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
import com.leejlredstar.redefinencm.kmp.ui.component.rememberPressMorphProgress
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalReducedMotion
import kotlinx.coroutines.launch
import kotlin.math.abs

private val SleeveGap = 8.dp

/** An uncontained shelf: equal sleeves, captions underneath, and no second page gutter. */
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
    val hasItems = playlists.isNotEmpty()
    var showAll by rememberSaveable(hasItems) { mutableStateOf(false) }
    val state = rememberLazyListState()
    val page = rememberPlaylistPageAction(state)
    val title = strings.recommendedPlaylists
    val foreground = Modifier.homeControl()

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val edge = homePlaylistCoverWidth(maxWidth)
        val showPager = !getPlatform().isMobile &&
            maxWidth >= 520.dp * LocalDensity.current.fontScale.coerceAtLeast(1f) && playlists.size > 1 &&
            edge * playlists.size + SleeveGap * (playlists.size - 1) > maxWidth
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ExpressiveSectionTitle(
                text = title,
                modifier = foreground,
                action = if (!hasItems) null else {
                    { PlaylistShelfActions(showPager, state, page, onViewAll = { showAll = true }) }
                },
            )
            if (isFromCache) ExpressiveCacheHint(isRefreshing, foreground)
            // A refresh or a failed request must not take existing sleeves away.
            if (hasItems && edge > 0.dp) {
                LazyRow(
                    state = state,
                    horizontalArrangement = Arrangement.spacedBy(SleeveGap),
                    modifier = Modifier.fillMaxWidth().shiftWheelPages(page).semantics {
                        collectionInfo = CollectionInfo(rowCount = 1, columnCount = playlists.size)
                    },
                ) {
                    itemsIndexed(playlists, key = { _, item -> item.id }) { index, item ->
                        PlaylistSleeve(item, index, edge, onClick = { onOpenPlaylist(item.id) })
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

// Preserve recommendation order and stable lazy keys in both views, even for a malformed cache.
internal fun openableHomePlaylists(items: List<HomePlaylist>): List<HomePlaylist> =
    items.asSequence().filter { it.id > 0L }.distinctBy { it.id }.toList()

/** Product sizing, based on this section's allotted width, not on the device or window. */
internal fun homePlaylistCoverWidth(available: Dp): Dp {
    val limit = available.coerceIn(0.dp, 200.dp)
    return (available * 0.5f).coerceIn(minOf(160.dp, limit), limit)
}

private val HomePlaylist.displayName: String get() = name.ifBlank { strings.untitledPlaylist }
private val HomePlaylist.playCountLabel: String? get() = plays.takeIf { it > 0L }?.let { strings.playlistPlays(compactCount(it)) }

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlaylistShelfActions(showPager: Boolean, state: LazyListState, page: (Int) -> Boolean, onViewAll: () -> Unit) {
    val viewAllLabel = strings.viewAllRecommendedPlaylists
    FlowRow(itemVerticalAlignment = Alignment.CenterVertically) {
        if (showPager) {
            val colors = IconButtonDefaults.iconButtonColors(
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
            )
            Row {
                IconButton(onClick = { page(-1) }, enabled = state.canScrollBackward, colors = colors) {
                    Icon(AppIcons.KeyboardArrowLeft, contentDescription = strings.carouselScrollBack)
                }
                IconButton(onClick = { page(1) }, enabled = state.canScrollForward, colors = colors) {
                    Icon(AppIcons.KeyboardArrowRight, contentDescription = strings.carouselScrollForward)
                }
            }
        }
        TextButton(onClick = onViewAll, modifier = Modifier.semantics { contentDescription = viewAllLabel }) {
            Text(strings.viewAll, modifier = Modifier.clearAndSetSemantics {})
        }
    }
}

@Composable
private fun PlaylistSleeve(item: HomePlaylist, index: Int, edge: Dp, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val press by rememberPressMorphProgress(interaction)
    val radius = 28.dp - 12.dp * press.coerceIn(0f, 1f)
    val shape = RoundedCornerShape(radius)
    val scheme = MaterialTheme.colorScheme
    Box(Modifier.width(edge)) {
        // The image can travel under the transparent status bar. The single hit target, ripple,
        // focus indicator and both real Text nodes belong to the clipped foreground layer.
        HomePlaylistArtwork(item, modifier = Modifier.size(edge), shape = shape)
        Column(
            Modifier.fillMaxWidth().homeControl()
                .clip(RoundedCornerShape(topStart = radius, topEnd = radius))
                .clickable(interactionSource = interaction, role = Role.Button, onClick = onClick)
                .semantics { collectionItemInfo = CollectionItemInfo(0, 1, index, 1) },
        ) {
            Spacer(Modifier.size(edge).then(if (focused) Modifier.border(2.dp, scheme.primary, shape) else Modifier))
            Text(
                text = item.displayName,
                modifier = Modifier.padding(top = 8.dp),
                style = MaterialTheme.typography.titleMedium,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            item.playCountLabel?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
        }
    }
}

/** One page of whole sleeves, measured in actual pixels; LazyListState clamps the partial end. */
internal fun homePlaylistPageDistance(viewport: Int, itemWidth: Int, gap: Int): Int {
    if (viewport <= 0 || itemWidth <= 0) return 0
    val stride = itemWidth + gap
    return stride * ((viewport + gap) / stride).coerceAtLeast(1)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun rememberPlaylistPageAction(state: LazyListState): (Int) -> Boolean {
    val scope = rememberCoroutineScope()
    val reducedMotion = LocalReducedMotion.current
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    return remember(state, scope, reducedMotion, spatial) {
        fun(direction: Int): Boolean {
            if (direction < 0 && !state.canScrollBackward || direction > 0 && !state.canScrollForward) return false
            val layout = state.layoutInfo
            val itemWidth = layout.visibleItemsInfo.firstOrNull()?.size ?: return false
            val delta = direction * homePlaylistPageDistance(layout.viewportSize.width, itemWidth, layout.mainAxisItemSpacing)
            if (delta == 0) return false
            // Don't queue a page for every high-resolution wheel event during a single animation.
            if (!state.isScrollInProgress) scope.launch {
                if (reducedMotion) state.scrollBy(delta.toFloat()) else state.animateScrollBy(delta.toFloat(), spatial)
            }
            return true
        }
    }
}

/** Native horizontal input stays native; unshifted vertical wheel events belong to the feed. */
private fun Modifier.shiftWheelPages(page: (Int) -> Boolean): Modifier = pointerInput(page) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type != PointerEventType.Scroll || !event.keyboardModifiers.isShiftPressed) continue
            val mouse = event.changes.firstOrNull { it.type == PointerType.Mouse && !it.isConsumed } ?: continue
            val (dx, dy) = mouse.scrollDelta
            if (abs(dy) > abs(dx) && page(if (dy > 0f) 1 else -1)) mouse.consume()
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
                        onClick = { onSelect(item.id) },
                        shapes = ListItemDefaults.segmentedShapes(index, items.size),
                        colors = ListItemDefaults.segmentedColors(containerColor = MaterialTheme.colorScheme.surfaceContainerLow),
                        leadingContent = { HomePlaylistArtwork(item, Modifier.size(48.dp), MaterialTheme.shapes.small) },
                        supportingContent = item.playCountLabel?.let { count -> { Text(count) } },
                    ) {
                        Text(item.displayName, style = MaterialTheme.typography.titleSmall)
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(strings.close) } },
    )
}
