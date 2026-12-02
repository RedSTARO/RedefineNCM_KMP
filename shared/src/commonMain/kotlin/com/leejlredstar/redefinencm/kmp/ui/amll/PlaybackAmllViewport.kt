/*
 * Copyright (c) 2026 AMLL contributors and RedefineNCM KMP contributors.
 * SPDX-License-Identifier: AGPL-3.0-only
 */
package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leejlredstar.amll.compose.AmllLyricAccessibilityLabels
import com.leejlredstar.amll.compose.AmllLyricDocument
import com.leejlredstar.amll.compose.AmllLyricViewport
import com.leejlredstar.amll.compose.AmllLyricVisualParameters
import com.leejlredstar.redefinencm.kmp.i18n.AppStrings
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.ui.theme.ContentAccentPalette
import com.leejlredstar.redefinencm.kmp.viewmodel.LyricPlaybackClock
import com.leejlredstar.redefinencm.kmp.viewmodel.NowPlayingViewModel
import kotlinx.coroutines.flow.collectLatest

/** The same renderer and playback clock for the full-lyric page and the inline pane. */
@Composable
internal fun PlaybackAmllViewport(
    document: AmllLyricDocument,
    mediaId: String,
    viewModel: NowPlayingViewModel,
    parameters: AmllLyricVisualParameters,
    androidPresentation: Boolean,
    modifier: Modifier = Modifier,
    onInteraction: () -> Unit = {},
) {
    val playerClock by viewModel.lyricClock.collectAsState(initial = viewModel.readLyricClock())
    val clock = playerClock.takeIf { it.mediaId == mediaId } ?: LyricPlaybackClock()
    val presentationPosition = key(mediaId) { rememberPresentationPosition(clock) }
    val language = strings
    val accessibility = remember(language) { language.amllAccessibilityLabels() }
    AmllLyricViewport(
        document = document,
        mediaId = mediaId,
        sampledPositionMs = clock.positionMs,
        positionState = presentationPosition,
        isPlaying = clock.advancing,
        parameters = parameters,
        androidPresentation = androidPresentation,
        seekGeneration = clock.seekGeneration,
        accessibility = accessibility,
        onSeek = viewModel::onLyricLineClick,
        onInteraction = onInteraction,
        modifier = modifier,
    )
}

internal fun AppStrings.amllAccessibilityLabels() = AmllLyricAccessibilityLabels(
    lyrics = lyricsA11yTitle,
    currentLyric = lyricsA11yCurrent,
    seekToLyric = lyricsA11ySeek,
    translation = ::lyricsA11yTranslation,
    pronunciation = ::lyricsA11yPronunciation,
    backingVocal = ::lyricsA11yBackingVocal,
    currentAnnouncement = ::lyricsA11yAnnouncement,
)

/** A paused clock has no frame subscription. A seek with the same position still re-anchors. */
@Composable
private fun rememberPresentationPosition(clock: LyricPlaybackClock): State<Long> {
    val latestClock = rememberUpdatedState(clock)
    val projection = produceState<Pair<LyricPlaybackClock, Long>?>(null) {
        snapshotFlow { latestClock.value }.collectLatest { sample ->
            if (!sample.advancing) return@collectLatest
            val anchored = coerceAmllPresentationPosition(sample.positionMs, sample.durationMs)
            val anchorFrame = withFrameNanos { it }
            var position = anchored
            value = sample to position
            while (sample.durationMs <= 0L || position < sample.durationMs) {
                position = amllPresentationPositionAt(
                    anchored, anchorFrame, withFrameNanos { it }, sample.durationMs,
                )
                value = sample to position
            }
        }
    }
    return remember(latestClock, projection) {
        derivedStateOf {
            val sample = latestClock.value
            if (sample.advancing && projection.value?.first == sample) {
                checkNotNull(projection.value).second
            } else {
                coerceAmllPresentationPosition(sample.positionMs, sample.durationMs)
            }
        }
    }
}

internal fun amllPresentationPositionAt(
    anchoredSampleMs: Long,
    anchorFrameNanos: Long,
    frameTimeNanos: Long,
    durationMs: Long,
): Long {
    val elapsedMs = (frameTimeNanos - anchorFrameNanos).coerceAtLeast(0L) / 1_000_000L
    return coerceAmllPresentationPosition(anchoredSampleMs + elapsedMs, durationMs)
}

private fun coerceAmllPresentationPosition(positionMs: Long, durationMs: Long): Long {
    val safePosition = positionMs.coerceAtLeast(0L)
    return if (durationMs > 0L) safePosition.coerceAtMost(durationMs) else safePosition
}

/** Lyrics without timing remain readable, without highlighting or a fake seek target. */
@Composable
internal fun UntimedLyrics(
    lines: List<String>,
    palette: ContentAccentPalette,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    LazyColumn(
        modifier = modifier,
        contentPadding = contentPadding,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item(key = "untimed-note") {
            Text(
                text = strings.lyricsUntimedNote,
                color = palette.secondaryOnQuietContainer,
                style = MaterialTheme.typography.labelMedium,
            )
        }
        itemsIndexed(lines) { _, line ->
            Text(
                text = line,
                color = palette.onPageEnd,
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
