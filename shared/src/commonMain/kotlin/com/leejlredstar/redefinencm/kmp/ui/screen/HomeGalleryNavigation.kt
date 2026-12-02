package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.carousel.CarouselItemDrawInfo
import androidx.compose.material3.carousel.CarouselState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun rememberGalleryNavigation(carousel: CarouselState, still: LazyListState, count: Int, morph: Boolean): GalleryNavigation {
    val scope = rememberCoroutineScope()
    val spring = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    return remember(carousel, still, count, morph, scope, spring) { GalleryNavigation(carousel, still, count, morph, scope, spring) }
}

/** On a wide rack several sleeves can be open on the same snap. Advance past the whole focal
 * range, not `currentItem + 1`: the second fully open sleeve can have the very same snap offset. */
@Stable
internal class GalleryNavigation(
    private val carousel: CarouselState,
    private val still: LazyListState,
    private val count: Int,
    private val morph: Boolean,
    private val scope: CoroutineScope,
    private val spring: AnimationSpec<Float>,
) {
    private val visible = mutableStateMapOf<Int, CarouselItemDrawInfo>()

    fun observe(index: Int, info: CarouselItemDrawInfo) { visible[index] = info }
    fun forget(index: Int) { visible.remove(index) }

    // Material publishes these measurements in the layer during placement. Only crossing a
    // keyline can invalidate the arrow state; raw drag fractions never recompose the header.
    private val focal by derivedStateOf<IntRange?>(structuralEqualityPolicy()) {
        var first = count
        var last = -1
        for ((index, info) in visible) {
            if (info.maxSize > 0f && info.size >= info.maxSize - 1f) {
                first = minOf(first, index)
                last = maxOf(last, index)
            }
        }
        if (last >= first) first..last else null
    }

    val canBack: Boolean get() = if (morph) (focal?.first ?: carousel.currentItem) > 0 else still.canScrollBackward
    val canForward: Boolean get() = if (morph) (focal?.last ?: carousel.currentItem) < count - 1 else still.canScrollForward

    fun step(direction: Int): Boolean {
        if (direction < 0 && !canBack || direction > 0 && !canForward || direction == 0) return false
        if (morph) {
            // Don't enqueue dozens of animations for one high-resolution wheel gesture.
            if (!carousel.isScrollInProgress) {
                val leading = (if (direction > 0) focal?.last else focal?.first) ?: carousel.currentItem
                val target = (leading + direction).coerceIn(0, count - 1)
                scope.launch { carousel.animateScrollToItem(target, spring) }
            }
        } else if (!still.isScrollInProgress) {
            val info = still.layoutInfo
            val width = info.visibleItemsInfo.firstOrNull()?.size ?: return false
            val distance = homePlaylistPageDistance(info.viewportSize.width, width, info.mainAxisItemSpacing)
            // Immediate, also from a partially scrolled last page; no animation or masking.
            scope.launch { still.scrollBy(direction * distance.toFloat()) }
        }
        return true
    }
}

internal fun homePlaylistPageDistance(viewport: Int, itemWidth: Int, gap: Int): Int {
    if (viewport <= 0 || itemWidth <= 0) return 0
    val stride = itemWidth + gap
    return stride * ((viewport + gap) / stride).coerceAtLeast(1)
}

/** Leave ordinary vertical wheel events to the feed and native horizontal scroll to Material. */
internal fun Modifier.galleryWheel(navigation: GalleryNavigation): Modifier = pointerInput(navigation) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type != PointerEventType.Scroll || !event.keyboardModifiers.isShiftPressed) continue
            val mouse = event.changes.firstOrNull { it.type == PointerType.Mouse && !it.isConsumed } ?: continue
            val (dx, dy) = mouse.scrollDelta
            if (abs(dy) > abs(dx) && navigation.step(if (dy > 0f) 1 else -1)) mouse.consume()
        }
    }
}
