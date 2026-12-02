package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import com.leejlredstar.amll.compose.AmllLyricDocument
import com.leejlredstar.amll.compose.buildAmllLyricDocument
import com.leejlredstar.amll.compose.lyric.LyricParser
import com.leejlredstar.redefinencm.kmp.lyric.LyricCapabilityLevel
import com.leejlredstar.redefinencm.kmp.viewmodel.LyricUiState
import com.leejlredstar.redefinencm.kmp.viewmodel.NowPlayingViewModel
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge

internal data class PlaybackLyrics(
    val state: LyricUiState,
    val document: AmllLyricDocument,
    val untimedLines: List<String>,
)

private val EmptyPlaybackDocument = AmllLyricDocument(emptyList())

internal data class PlaybackLyricInputs(
    val currentMediaId: String?,
    val lyricMediaId: String?,
    val state: LyricUiState,
    val lyricMap: Map<Long?, String?> = emptyMap(),
    val wordLines: List<LyricParser.WordLine> = emptyList(),
    val untimedLines: List<String> = emptyList(),
    val translatedLrc: String = "",
    val romanLrc: String = "",
    val showTranslated: Boolean = false,
    val showRoman: Boolean = false,
) {
    fun forMedia(mediaId: String?): PlaybackLyrics {
        val scopedState = when {
            mediaId == null -> LyricUiState.Idle
            mediaId != currentMediaId || mediaId != lyricMediaId -> LyricUiState.Loading
            else -> state
        }
        if (scopedState !is LyricUiState.Content) {
            return PlaybackLyrics(scopedState, EmptyPlaybackDocument, emptyList())
        }
        // TTML already attaches supplements to the exact paragraph/vocal. Its LRC fields are
        // compatibility projections and cannot distinguish concurrent foreground or backing vocals.
        val hasEmbeddedSupplements = scopedState.capabilityLevel == LyricCapabilityLevel.TTML_FULL
        return PlaybackLyrics(
            state = scopedState,
            document = buildAmllLyricDocument(
                lyricMap = lyricMap,
                wordLines = wordLines,
                translatedLrc = if (hasEmbeddedSupplements) "" else translatedLrc,
                romanLrc = if (hasEmbeddedSupplements) "" else romanLrc,
                showTranslated = showTranslated,
                showRoman = showRoman,
            ),
            untimedLines = if (scopedState.capabilityLevel == LyricCapabilityLevel.UNSYNCED) untimedLines else emptyList(),
        )
    }
}

/** Read the already requested lyrics for both the embedded and the full-screen surfaces. */
@Composable
internal fun rememberPlaybackLyrics(viewModel: NowPlayingViewModel, mediaId: String?): PlaybackLyrics = key(viewModel) {
    // The ViewModel publishes media and lyric fields together on Main. Use these flows as
    // invalidations and read all current values in one turn, rather than combining individually
    // delivered samples that can temporarily pair the new lyric ID with the previous payload.
    val updates = remember(viewModel) {
        merge(
            viewModel.currentMedia,
            viewModel.lyricMediaId,
            viewModel.lyricUiState,
            viewModel.lyricMap,
            viewModel.wordLyricLines,
            viewModel.untimedLyricLines,
            viewModel.rawTranslatedLyric,
            viewModel.rawRomanLyric,
            viewModel.showTranslatedLyric,
            viewModel.showRomanLyric,
        ).conflate().map { viewModel.lyricInputs() }
    }
    val initial = remember(viewModel) { viewModel.lyricInputs() }
    val inputs by updates.collectAsState(initial = initial)
    remember(mediaId, inputs) { inputs.forMedia(mediaId) }
}

private fun NowPlayingViewModel.lyricInputs() = PlaybackLyricInputs(
    currentMediaId = currentMedia.value?.id,
    lyricMediaId = lyricMediaId.value,
    state = lyricUiState.value,
    lyricMap = lyricMap.value,
    wordLines = wordLyricLines.value,
    untimedLines = untimedLyricLines.value,
    translatedLrc = rawTranslatedLyric.value,
    romanLrc = rawRomanLyric.value,
    showTranslated = showTranslatedLyric.value,
    showRoman = showRomanLyric.value,
)
