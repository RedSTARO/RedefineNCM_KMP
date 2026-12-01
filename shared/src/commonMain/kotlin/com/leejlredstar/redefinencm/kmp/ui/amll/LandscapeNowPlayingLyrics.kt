package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.leejlredstar.amll.compose.AmllLyricDocument
import com.leejlredstar.amll.compose.AmllLyricGroup
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.i18n.text
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestoreState
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLayout
import com.leejlredstar.redefinencm.kmp.viewmodel.LyricUiState
import com.leejlredstar.redefinencm.kmp.viewmodel.NowPlayingViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

// Layout and text proportions are from the Now Playing reference, not Material tokens.
private const val LyricAnchorFraction = 0.29f
private const val LyricGroupGapEm = 0.88f
private const val LyricLineHeightEm = 1.23f
private const val LyricReadIdleMillis = 4_000L

@Composable
internal fun LandscapeNowPlayingLyrics(
    viewModel: NowPlayingViewModel,
    mediaId: String?,
    reducedMotion: Boolean,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    val lyrics = rememberPlaybackLyrics(viewModel, mediaId)
    when {
        lyrics.untimedLines.isNotEmpty() -> key(mediaId) {
            LandscapeUntimedLyrics(lyrics.untimedLines, fontSize, modifier)
        }
        mediaId != null && lyrics.document.groups.isNotEmpty() -> {
            val position = viewModel.currentPosition.collectAsState()
            val activeGroupIndex by remember(lyrics.document, position) {
                derivedStateOf { lyrics.document.activeGroupIndexAt(position.value) }
            }
            LandscapeNowPlayingLyricsContent(
                document = lyrics.document,
                activeGroupIndex = activeGroupIndex,
                mediaId = mediaId,
                reducedMotion = reducedMotion,
                fontSize = fontSize,
                modifier = modifier,
                onSeek = viewModel::onLyricLineClick,
            )
        }
        else -> {
            val restoreState by viewModel.playerStatusRestoreState.collectAsState()
            LandscapeLyricStatus(
                state = lyrics.state,
                hasMedia = mediaId != null,
                isRestoring = restoreState is PlayerStatusRestoreState.Loading,
                onRetry = {
                    if (mediaId != null && viewModel.currentMedia.value?.id == mediaId) viewModel.retryLyrics()
                },
                modifier = modifier,
            )
        }
    }
}

/** A bounded, data-only lyric viewport that can also render a fixture without a player. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun LandscapeNowPlayingLyricsContent(
    document: AmllLyricDocument,
    activeGroupIndex: Int,
    mediaId: String,
    reducedMotion: Boolean,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    onSeek: ((String, Long) -> Unit)? = null,
) {
    if (document.groups.isEmpty()) return
    key(mediaId) {
        val targetIndex = activeGroupIndex.coerceIn(document.groups.indices)
        // Offset zero means the start of the content, below its top padding. LazyColumn also
        // measures the preceding item into that padding, even on the very first composition.
        val listState = rememberLazyListState(initialFirstVisibleItemIndex = targetIndex)
        var reading by remember { mutableStateOf(false) }
        var userScrollVersion by remember { mutableIntStateOf(0) }
        var seekTarget by remember { mutableIntStateOf(-1) }
        val beginReading: () -> Unit = remember {
            {
                reading = true
                userScrollVersion++
                seekTarget = -1
            }
        }
        val scrollObserver = remember {
            object : NestedScrollConnection {
                override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                    if (source == NestedScrollSource.UserInput && available.y != 0f) beginReading()
                    return Offset.Zero
                }
            }
        }
        LaunchedEffect(listState) {
            snapshotFlow { Triple(reading, listState.isScrollInProgress, userScrollVersion) }
                .collectLatest { (isReading, isScrolling, _) ->
                    if (isReading && !isScrolling) {
                        delay(LyricReadIdleMillis)
                        reading = false
                        seekTarget = -1
                    }
                }
        }
        LaunchedEffect(activeGroupIndex, seekTarget) {
            if (seekTarget >= 0 && activeGroupIndex == seekTarget) {
                reading = false
                seekTarget = -1
            }
        }
        val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
        LaunchedEffect(listState, document, targetIndex, reading, reducedMotion, spatial) {
            if (reading) return@LaunchedEffect
            if (listState.firstVisibleItemIndex == targetIndex && listState.firstVisibleItemScrollOffset == 0) {
                return@LaunchedEffect
            }
            val offset = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == targetIndex }?.offset
            if (reducedMotion || offset == null) listState.scrollToItem(targetIndex)
            else if (offset != 0) listState.animateScrollBy(offset.toFloat(), spatial)
        }

        val style = landscapeLyricStyle(fontSize)
        val secondaryStyle = style.copy(
            fontSize = maxOf(style.fontSize.value * 0.5f, MaterialTheme.typography.bodySmall.fontSize.value).sp,
            fontWeight = FontWeight.SemiBold,
        )
        val gap = with(LocalDensity.current) { style.fontSize.toDp() } * LyricGroupGapEm
        val seekLabel = strings.lyricsSeekToLine
        LandscapeLyricList(
            state = listState,
            following = true,
            featherAfterIndex = targetIndex.takeUnless { reading || reducedMotion },
            modifier = modifier.nestedScroll(scrollObserver).observeLyricWheel(beginReading),
        ) {
            itemsIndexed(document.groups, key = { _, group -> group.id }) { index, group ->
                val interaction = if (onSeek != null) remember { MutableInteractionSource() } else null
                val focused = interaction?.collectIsFocusedAsState()?.value == true
                val clickModifier = if (onSeek != null) {
                    Modifier.clickable(
                        interactionSource = interaction,
                        indication = ripple(color = Color.White),
                        onClickLabel = seekLabel,
                        onClick = {
                            if (reading) seekTarget = index
                            onSeek(mediaId, group.mainLine.sourceStartTimeMs)
                        },
                    ).heightIn(min = ExpressiveLayout.MinimumTouchTarget)
                } else Modifier
                val emphasis = landscapeLyricEmphasis(index - targetIndex, reading || focused, reducedMotion)
                val radius = gap * emphasis.blurInGaps
                Column(
                    Modifier.fillMaxWidth()
                        .then(clickModifier)
                        .semantics { if (index == activeGroupIndex) selected = true }
                        .padding(bottom = gap),
                ) {
                    LandscapeLyricGroup(
                        group = group,
                        style = style,
                        secondaryStyle = secondaryStyle,
                        color = Color.White.copy(alpha = emphasis.opacity),
                        modifier = if (radius.value > 0f) {
                            Modifier.blur(radius, edgeTreatment = BlurredEdgeTreatment.Unbounded)
                        } else Modifier,
                    )
                }
            }
        }
    }
}

/** Observe input without consuming it; Compose still handles wheel deltas and drag/fling. */
private fun Modifier.observeLyricWheel(onScroll: () -> Unit): Modifier = pointerInput(onScroll) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            if (event.type == PointerEventType.Scroll && event.changes.any { it.scrollDelta.y != 0f }) onScroll()
        }
    }
}

internal data class LandscapeLyricEmphasis(val opacity: Float, val blurInGaps: Float = 0f)

internal fun landscapeLyricEmphasis(
    distanceFromAnchor: Int,
    reading: Boolean,
    reducedMotion: Boolean,
): LandscapeLyricEmphasis = when {
    reading || distanceFromAnchor == 0 -> LandscapeLyricEmphasis(1f)
    reducedMotion -> LandscapeLyricEmphasis(0.68f)
    // Static following-state appearance from the reference; not Material state-layer opacities.
    distanceFromAnchor == -1 -> LandscapeLyricEmphasis(0.18f, 0.06f)
    distanceFromAnchor == 1 -> LandscapeLyricEmphasis(0.22f, 0.05f)
    distanceFromAnchor == 2 -> LandscapeLyricEmphasis(0.15f, 0.075f)
    else -> LandscapeLyricEmphasis(0.09f, 0.085f)
}

@Composable
private fun landscapeLyricStyle(fontSize: TextUnit): TextStyle {
    val base = MaterialTheme.typography.headlineLarge
    return base.copy(
        fontSize = fontSize.takeIf { it.isSp && it.value.isFinite() && it.value > 0f } ?: base.fontSize,
        fontWeight = FontWeight.Bold,
        lineHeight = LyricLineHeightEm.em,
        letterSpacing = (-0.013f).em,
        textGeometricTransform = TextGeometricTransform(scaleX = 0.89f),
    )
}

@Composable
private fun LandscapeLyricGroup(
    group: AmllLyricGroup,
    style: TextStyle,
    secondaryStyle: TextStyle,
    color: Color,
    modifier: Modifier,
) {
    Column(modifier) {
        val line = group.mainLine
        Text(line.mainText, style = style, color = color)
        group.backgroundLine?.mainText?.takeIf(String::isNotBlank)?.let { Text(it, style = secondaryStyle, color = color) }
        line.translatedText?.takeIf(String::isNotBlank)?.let { Text(it, style = secondaryStyle, color = color) }
        val roman = line.romanText?.takeIf(String::isNotBlank) ?: line.words
            .mapNotNull { it.romanWord?.takeIf(String::isNotBlank) }.joinToString(" ")
        if (roman.isNotBlank()) Text(roman, style = secondaryStyle, color = color)
    }
}

@Composable
private fun LandscapeUntimedLyrics(lines: List<String>, fontSize: TextUnit, modifier: Modifier) {
    val style = landscapeLyricStyle(fontSize)
    val gap = with(LocalDensity.current) { style.fontSize.toDp() } * LyricGroupGapEm
    LandscapeLyricList(state = rememberLazyListState(), following = false, modifier = modifier) {
        item(key = "untimed-note") {
            Text(
                strings.lyricsUntimedNote,
                modifier = Modifier.padding(bottom = gap),
                style = MaterialTheme.typography.labelMedium,
                color = Color.White.copy(alpha = 0.8f),
            )
        }
        items(lines) { line ->
            Text(line, modifier = Modifier.padding(bottom = gap), style = style, color = Color.White)
        }
    }
}

@Composable
private fun LandscapeLyricList(
    state: LazyListState,
    following: Boolean,
    modifier: Modifier,
    featherAfterIndex: Int? = null,
    content: LazyListScope.() -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize().clipToBounds()) {
        if (!constraints.hasBoundedHeight || maxHeight.value <= 0f) return@BoxWithConstraints
        val anchor = maxHeight * LyricAnchorFraction
        LazyColumn(
            modifier = Modifier.fillMaxSize().then(
                if (featherAfterIndex != null) Modifier.featherLyricBottom(state, featherAfterIndex) else Modifier,
            ),
            state = state,
            contentPadding = PaddingValues(
                top = anchor,
                // Even the last group must be able to reach the exact same anchor.
                bottom = if (following) maxHeight - anchor else maxHeight * 0.12f,
            ),
            content = content,
        )
    }
}

private fun Modifier.featherLyricBottom(state: LazyListState, activeIndex: Int): Modifier =
    graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache {
            val layout = state.layoutInfo
            val active = layout.visibleItemsInfo.firstOrNull { it.index == activeIndex }
            // Keep the active group outside the mask, including when large text wraps.
            val activeBottom = if (active != null) active.offset + active.size - layout.viewportStartOffset else 0
            val fadeStart = maxOf(size.height * 0.87f, activeBottom.toFloat())
            if (fadeStart >= size.height) {
                onDrawWithContent { drawContent() }
            } else {
                val mask = Brush.verticalGradient(
                    listOf(Color.Black, Color.Transparent),
                    startY = fadeStart,
                    endY = size.height,
                )
                onDrawWithContent {
                    drawContent()
                    drawRect(mask, blendMode = BlendMode.DstIn)
                }
            }
        }

@Composable
private fun LandscapeLyricStatus(
    state: LyricUiState,
    hasMedia: Boolean,
    isRestoring: Boolean,
    onRetry: () -> Unit,
    modifier: Modifier,
) {
    val message = when (state) {
        LyricUiState.Idle -> when {
            hasMedia -> strings.restoringLyrics
            isRestoring -> strings.restoringPlayback
            else -> strings.nothingPlayingYet
        }
        LyricUiState.Loading -> strings.loadingLyrics
        is LyricUiState.Unsupported -> state.message.text
        is LyricUiState.Error -> state.message.text
        is LyricUiState.Empty, is LyricUiState.Content -> strings.noLyrics
    }
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text(
                message,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                color = Color.White.copy(alpha = 0.84f),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (state is LyricUiState.Error) {
                TextButton(onClick = onRetry, colors = ButtonDefaults.textButtonColors(contentColor = Color.White)) {
                    Text(strings.retry)
                }
            }
        }
    }
}
