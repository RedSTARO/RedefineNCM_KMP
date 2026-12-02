package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.collectionInfo
import androidx.compose.ui.semantics.collectionItemInfo
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLayout
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveSectionTitle
import com.leejlredstar.redefinencm.kmp.ui.component.formatPlaybackDuration
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons

/** The opening cuts of this edition. Selecting one still plays from its index in the *full* list. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeTrackList(
    tracks: List<MediaInfo>, currentId: String?, playing: Boolean, onTrack: (Int) -> Unit, onBrowse: () -> Unit,
) {
    val count = minOf(3, tracks.size)
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box(Modifier.fillMaxWidth().heightIn(min = 48.dp).homeControl(), contentAlignment = Alignment.CenterStart) {
            ExpressiveSectionTitle(
                strings.homeOpeningTracks, onClick = onBrowse, onClickLabel = strings.viewAllDailyPicks,
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val textBudget = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
            Column(
                modifier = Modifier.semantics { collectionInfo = CollectionInfo(count, 1) },
                verticalArrangement = Arrangement.spacedBy(ExpressiveLayout.ConnectedItemGap),
            ) {
                repeat(count) { index ->
                    val track = tracks[index]
                    val current = track.id == currentId
                    val playbackLabel = if (playing) strings.playing else strings.paused
                    SegmentedListItem(
                        onClick = { onTrack(index) }, shapes = ListItemDefaults.segmentedShapes(index, count),
                        colors = ListItemDefaults.segmentedColors(containerColor = if (current) colors.secondaryContainer else colors.surfaceContainer),
                        modifier = Modifier.fillMaxWidth().homeControl().semantics {
                            role = Role.Button
                            collectionItemInfo = CollectionItemInfo(index, 1, 0, 1)
                            if (current) stateDescription = playbackLabel
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        leadingContent = {
                            Box(Modifier.widthIn(min = 28.dp).clearAndSetSemantics {}, contentAlignment = Alignment.CenterStart) {
                                if (current) {
                                    Icon(if (playing) AppIcons.GraphicEq else AppIcons.Pause, null, tint = colors.onSecondaryContainer)
                                } else {
                                    Text((index + 1).toString().padStart(2, '0'), color = colors.onSurfaceVariant, style = type.titleMedium)
                                }
                            }
                        },
                        supportingContent = {
                            Text(
                                track.artist.ifBlank { strings.unknownArtist }, style = type.bodyMedium,
                                color = if (current) colors.onSecondaryContainer else colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingContent = if (textBudget >= 260.dp && track.duration > 0) {
                            { Text(formatPlaybackDuration(track.duration), style = type.labelMedium,
                                color = if (current) colors.onSecondaryContainer else colors.onSurfaceVariant) }
                        } else null,
                    ) {
                        Text(
                            track.title.ifBlank { strings.unknownSong }, style = type.titleMedium,
                            color = if (current) colors.onSecondaryContainer else colors.onSurface,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun HomeAccountInvite(expired: Boolean, onLogin: () -> Unit, modifier: Modifier = Modifier) {
    HomeNotice(
        title = if (expired) strings.signInExpiredTitle else strings.signInToSeeRecommendationsTitle,
        message = if (expired) strings.signInExpiredMessage else strings.signInToSeeRecommendationsMessage,
        icon = if (expired) AppIcons.Lock else AppIcons.Album,
        action = strings.signIn, onClick = onLogin, modifier = modifier,
    )
}

/** Subordinate to the playable feature, not a second centered hero or an all-page error. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeNotice(
    title: String, message: String?, icon: ImageVector, action: String, onClick: () -> Unit,
    modifier: Modifier = Modifier, error: Boolean = false,
) {
    val scheme = MaterialTheme.colorScheme
    val foreground = if (error) scheme.onErrorContainer else scheme.onSurface
    Surface(
        modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.largeIncreased,
        color = if (error) scheme.errorContainer else scheme.surfaceContainer, contentColor = foreground,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().homeControl().padding(20.dp)) {
            val inline = maxWidth >= 560.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val details: @Composable (Modifier) -> Unit = { slot ->
                Column(slot.semantics { if (error) liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    if (!message.isNullOrBlank() && message != title) Text(
                        message, style = MaterialTheme.typography.bodyMedium,
                        color = if (error) foreground else scheme.onSurfaceVariant,
                        modifier = Modifier.widthIn(max = 580.dp),
                    )
                }
            }
            val button: @Composable () -> Unit = {
                FilledTonalButton(
                    onClick = onClick, shapes = ButtonDefaults.shapes(),
                    colors = if (error) ButtonDefaults.filledTonalButtonColors(containerColor = scheme.error, contentColor = scheme.onError)
                        else ButtonDefaults.filledTonalButtonColors(),
                ) { Text(action) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = if (inline) Alignment.CenterVertically else Alignment.Top) {
                Icon(icon, null, modifier = Modifier.padding(top = if (inline) 0.dp else 3.dp).size(24.dp))
                if (inline) {
                    details(Modifier.weight(1f))
                    button()
                } else {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        details(Modifier.fillMaxWidth())
                        button()
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeRecognitionLink(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val openLabel = strings.openSongRecognition
    Surface(
        onClick = onOpen, modifier = modifier.fillMaxWidth().homeControl().semantics {
            role = Role.Button
            onClick(label = openLabel, action = null)
        },
        color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer, shape = MaterialTheme.shapes.largeIncreased,
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(AppIcons.Mic, null)
            Column(Modifier.weight(1f)) {
                Text(strings.songRecognition, style = MaterialTheme.typography.titleMediumEmphasized)
                Text(strings.songRecognitionCardHint, style = MaterialTheme.typography.bodyMedium)
            }
            Icon(AppIcons.KeyboardArrowRight, null)
        }
    }
}
