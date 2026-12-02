package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.transition.SmartPlaylistPreview
import com.leejlredstar.redefinencm.kmp.transition.SmartPlaylistProgress
import com.leejlredstar.redefinencm.kmp.transition.SmartPlaylistService
import com.leejlredstar.redefinencm.kmp.transition.SongTransitionCoordinator
import com.leejlredstar.redefinencm.kmp.transition.SongTransitionMode
import com.leejlredstar.redefinencm.kmp.transition.TransitionCapability
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.koin.compose.koinInject

private sealed interface MixDialog {
    data object Explain : MixDialog
    data object Analyze : MixDialog
    data object Failed : MixDialog
    data class Preview(val result: SmartPlaylistPreview) : MixDialog
}

/** Render at screen scope, not in a lazy item whose composition can be recycled while analyzing. */
@Composable
internal fun rememberSmartPlaylistAction(
    tracks: List<MediaInfo>,
    player: PlatformPlayer,
    active: Boolean,
    sourceStillCurrent: () -> Boolean,
    onPlay: (List<MediaInfo>) -> Unit,
    service: SmartPlaylistService = koinInject(),
    transitions: SongTransitionCoordinator = koinInject(),
): (() -> Unit)? {
    var dialog by remember(tracks, active) { mutableStateOf<MixDialog?>(null) }
    var progress by remember(tracks, active) { mutableStateOf<SmartPlaylistProgress?>(null) }
    val stillCurrent by rememberUpdatedState(sourceStillCurrent)
    val supportsMatch = player.transitionCapability == TransitionCapability.TEMPO_MATCHED
    val available = active && tracks.size >= 2 && supportsMatch
    if (!available) return null
    val open = { if (stillCurrent()) dialog = MixDialog.Explain }
    val visible = dialog ?: return open
    if (visible == MixDialog.Analyze) {
        LaunchedEffect(tracks) {
            try {
                val result = service.prepare(tracks) { progress = it }
                currentCoroutineContext().ensureActive()
                dialog = if (stillCurrent()) MixDialog.Preview(result) else null
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                dialog = if (stillCurrent()) MixDialog.Failed else null
            }
        }
    }
    AlertDialog(
        onDismissRequest = { dialog = null },
        icon = { Icon(AppIcons.QueueMusic, contentDescription = null) },
        title = { Text(strings.smartPlaylistTitle) },
        text = {
            when (visible) {
                MixDialog.Explain -> Text(strings.smartPlaylistExplain(tracks.size, SmartPlaylistService.MAX_NEW_ANALYSES))
                MixDialog.Analyze -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val status = progress
                    Text(
                        if (status != null && status.completed < status.total) strings.smartPlaylistProgress(status.completed, status.total)
                        else strings.smartPlaylistPreparing,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    if (status != null && status.completed < status.total) {
                        LinearProgressIndicator(progress = { status.completed.toFloat() / status.total }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
                MixDialog.Failed -> Text(strings.smartPlaylistFailed)
                is MixDialog.Preview -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(strings.smartPlaylistPlayNote)
                    SmartPlaylistPreviewList(visible.result)
                }
            }
        },
        dismissButton = { TextButton(onClick = { dialog = null }) { Text(strings.cancel) } },
        confirmButton = {
            when (visible) {
                MixDialog.Explain, MixDialog.Failed -> TextButton(onClick = {
                    if (stillCurrent()) {
                        progress = null
                        dialog = MixDialog.Analyze
                    } else dialog = null
                }) { Text(if (visible == MixDialog.Failed) strings.retry else strings.smartPlaylistStart) }
                MixDialog.Analyze -> Unit
                is MixDialog.Preview -> TextButton(onClick = {
                    dialog = null
                    if (available && stillCurrent()) {
                        transitions.setMode(SongTransitionMode.SMART)
                        if (player.shuffleEnabled.value) player.setShuffleEnabled(false)
                        onPlay(visible.result.tracks)
                    }
                }) { Text(strings.smartPlaylistPlay) }
            }
        },
    )
    return open
}

@Composable
internal fun SmartPlaylistButton(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    OutlinedButton(onClick = onOpen, modifier = modifier) { Text(strings.smartPlaylistTitle) }
}

@Composable
private fun SmartPlaylistPreviewList(preview: SmartPlaylistPreview) {
    val order = preview.order
    LazyColumn(modifier = Modifier.heightIn(max = 400.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "summary") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(strings.smartPlaylistMatches(order.originalConfirmedPairs, order.confirmedPairs, order.totalPairs),
                    style = MaterialTheme.typography.titleSmall)
                Text(strings.smartPlaylistMeasured(preview.analyzedCount))
                if (order.estimatedPairs > 0) Text(strings.smartPlaylistEstimated(order.estimatedPairs))
                if (order.occurrenceIndices.withIndex().all { (i, value) -> i == value }) Text(strings.smartPlaylistPreserved)
            }
        }
        itemsIndexed(preview.tracks, key = { index, _ -> index }) { index, track ->
            Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text(strings.smartPlaylistTrack(index + 1, track.title), maxLines = 2, overflow = TextOverflow.Ellipsis)
                track.artist.takeIf(String::isNotBlank)?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
