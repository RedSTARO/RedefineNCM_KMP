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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.leejlredstar.amll.compose.AmllLyricDocument
import com.leejlredstar.amll.compose.AmllLyricViewport
import com.leejlredstar.amll.compose.AmllLyricVisualParameters
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.player.PlayerState
import com.leejlredstar.redefinencm.kmp.ui.theme.ContentAccentPalette
import com.leejlredstar.redefinencm.kmp.viewmodel.NowPlayingViewModel
import kotlinx.coroutines.flow.collect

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
    val position by viewModel.currentPosition.collectAsState()
    val duration by viewModel.songLength.collectAsState()
    val isPlaying by viewModel.isPlaying.collectAsState()
    val playerState by viewModel.playerState.collectAsState()
    val presentationPosition = key(mediaId) {
        rememberPresentationPosition(
            sampledPositionMs = position,
            durationMs = duration,
            // Reduced motion changes the layout animations, not the word timing.
            advancing = isPlaying && playerState == PlayerState.PLAYING,
        )
    }
    AmllLyricViewport(
        document = document,
        mediaId = mediaId,
        sampledPositionMs = position,
        positionState = presentationPosition,
        isPlaying = isPlaying,
        parameters = parameters,
        androidPresentation = androidPresentation,
        onSeek = viewModel::onLyricLineClick,
        onInteraction = onInteraction,
        modifier = modifier,
    )
}

/** Advance the player's position sample on each frame so AMLL's word masks follow the audio. */
@Composable
private fun rememberPresentationPosition(
    sampledPositionMs: Long,
    durationMs: Long,
    advancing: Boolean,
): State<Long> {
    val latestSampledPosition = rememberUpdatedState(sampledPositionMs)
    return produceState(
        initialValue = coerceAmllPresentationPosition(sampledPositionMs, durationMs),
        durationMs,
        advancing,
    ) {
        if (!advancing) {
            snapshotFlow { latestSampledPosition.value }.collect { sample ->
                value = coerceAmllPresentationPosition(sample, durationMs)
            }
            return@produceState
        }

        var observedSample = latestSampledPosition.value
        var anchoredSample = coerceAmllPresentationPosition(observedSample, durationMs)
        var anchorFrameNanos: Long? = null
        while (true) {
            val frameTimeNanos = withFrameNanos { it }
            val currentSample = latestSampledPosition.value
            if (anchorFrameNanos == null || currentSample != observedSample) {
                observedSample = currentSample
                anchoredSample = coerceAmllPresentationPosition(currentSample, durationMs)
                anchorFrameNanos = frameTimeNanos
            }

            value = amllPresentationPositionAt(
                anchoredSampleMs = anchoredSample,
                anchorFrameNanos = checkNotNull(anchorFrameNanos),
                frameTimeNanos = frameTimeNanos,
                durationMs = durationMs,
            )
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
