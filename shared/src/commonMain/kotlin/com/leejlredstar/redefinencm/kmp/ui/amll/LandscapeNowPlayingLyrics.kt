package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.leejlredstar.amll.compose.calculateAmllLyricVisualParameters
import com.leejlredstar.redefinencm.kmp.lyric.LyricStateOverlay
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestoreState
import com.leejlredstar.redefinencm.kmp.ui.theme.ContentAccentPalette
import com.leejlredstar.redefinencm.kmp.viewmodel.NowPlayingViewModel

/** Host the full-lyric page's viewport in just the right pane, under no transport overlay. */
@Composable
internal fun LandscapeNowPlayingLyrics(
    viewModel: NowPlayingViewModel,
    mediaId: String?,
    androidPresentation: Boolean,
    reducedMotion: Boolean,
    palette: ContentAccentPalette,
    topOverlap: Dp,
    modifier: Modifier = Modifier,
) {
    val (state, document, untimedLines) = rememberPlaybackLyrics(viewModel, mediaId)
    BoxWithConstraints(modifier.fillMaxSize()) {
        when {
            untimedLines.isNotEmpty() -> key(mediaId) {
                UntimedLyrics(
                    lines = untimedLines,
                    palette = palette,
                    // Start below the system icons, but let the lines scroll behind them.
                    contentPadding = PaddingValues(
                        start = 20.dp, top = 12.dp + topOverlap, end = 20.dp, bottom = 12.dp,
                    ),
                    modifier = Modifier.fillMaxSize(),
                )
            }
            mediaId != null && document.groups.isNotEmpty() -> {
                val width = maxWidth
                val height = maxHeight
                val parameters = remember(width, height, reducedMotion) {
                    calculateAmllLyricVisualParameters(
                        viewportWidthDp = width.value,
                        viewportHeightDp = height.value,
                        reducedMotion = reducedMotion,
                    )
                }
                PlaybackAmllViewport(
                    document = document,
                    mediaId = mediaId,
                    viewModel = viewModel,
                    parameters = parameters,
                    androidPresentation = androidPresentation,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            else -> {
                val restoreState by viewModel.playerStatusRestoreState.collectAsState()
                // The empty/loading/error UI is not scrollable lyric content; keep it below the bar.
                Box(
                    Modifier.fillMaxSize().padding(top = topOverlap),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        LyricStateOverlay(
                            state = state,
                            hasMedia = mediaId != null,
                            isPlayerRestoring = restoreState is PlayerStatusRestoreState.Loading,
                            onRetry = {
                                if (mediaId != null && viewModel.currentMedia.value?.id == mediaId) viewModel.retryLyrics()
                            },
                        )
                    }
                }
            }
        }
    }
}
