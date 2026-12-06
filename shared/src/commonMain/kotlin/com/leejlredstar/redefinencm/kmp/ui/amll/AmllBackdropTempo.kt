package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.transition.PlaybackTempoSource
import org.koin.compose.koinInject

@Composable
internal fun rememberAmllBackdropBpm(
    player: PlatformPlayer,
    mediaId: String?,
    occurrence: Long,
    enabled: Boolean,
): Double? {
    if (mediaId == null) return null
    val lifecycle by LocalLifecycleOwner.current.lifecycle.currentStateAsState()
    val active = enabled && lifecycle.isAtLeast(Lifecycle.State.STARTED)
    // Recheck the cache when resuming, and never give a new selection the old target speed.
    var bpm by remember(player, mediaId, occurrence, active) { mutableStateOf<Double?>(null) }
    if (active) {
        val tempo = koinInject<PlaybackTempoSource>()
        LaunchedEffect(player, mediaId, occurrence, tempo) {
            tempo.observeSelectionBpm(player, mediaId, occurrence).collect { bpm = it }
        }
    }
    return bpm
}
