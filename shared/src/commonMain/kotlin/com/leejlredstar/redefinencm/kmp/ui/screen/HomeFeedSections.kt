package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CollectionInfo
import androidx.compose.ui.semantics.CollectionItemInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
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
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveArtwork
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveSectionTitle
import com.leejlredstar.redefinencm.kmp.ui.component.formatPlaybackDuration
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons

/**
 * The opening cuts of this edition, in the same list language as every other track list: cover
 * thumbnail, title, artist, duration. A playing row is marked by its equalizer and spoken state,
 * never by tint alone. Selecting one still plays from its index in the *full* Daily Picks list.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun HomeOpeningTracks(
    tracks: List<MediaInfo>,
    currentId: String?,
    playing: Boolean,
    onTrack: (Int) -> Unit,
    onBrowse: () -> Unit,
) {
    val count = minOf(3, tracks.size)
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ExpressiveSectionTitle(
            strings.homeOpeningTracks, onClick = onBrowse, onClickLabel = strings.viewAllDailyPicks,
            modifier = Modifier.homeControl(),
        )
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val textBudget = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
            Column(
                modifier = Modifier.semantics { collectionInfo = CollectionInfo(count, 1) },
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                repeat(count) { index ->
                    val track = tracks[index]
                    val current = track.id == currentId
                    val playbackLabel = if (playing) strings.playing else strings.paused
                    val content = if (current) colors.onSecondaryContainer else colors.onSurface
                    val support = if (current) colors.onSecondaryContainer.copy(alpha = 0.78f) else colors.onSurfaceVariant
                    val interaction = remember(track.id) { MutableInteractionSource() }
                    SegmentedListItem(
                        onClick = { onTrack(index) },
                        shapes = ListItemDefaults.segmentedShapes(index, count),
                        colors = ListItemDefaults.segmentedColors(
                            containerColor = if (current) colors.secondaryContainer else colors.surfaceContainer,
                            contentColor = content,
                            leadingContentColor = support,
                            supportingContentColor = support,
                            trailingContentColor = support,
                        ),
                        interactionSource = interaction,
                        modifier = Modifier.fillMaxWidth().homeControl().semantics {
                            role = Role.Button
                            collectionItemInfo = CollectionItemInfo(index, 1, 0, 1)
                            if (current) stateDescription = playbackLabel
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        leadingContent = {
                            ExpressiveArtwork(
                                model = track.artworkUri.takeIf(String::isNotBlank),
                                contentDescription = null,
                                modifier = Modifier.size(48.dp),
                                shape = MaterialTheme.shapes.small,
                                pressInteractionSource = interaction,
                                containerColor = if (current) colors.secondaryContainer else colors.surfaceContainerHighest,
                                contentColor = support,
                                placeholderIcon = AppIcons.MusicNote,
                                placeholderIconSize = 20.dp,
                            )
                        },
                        supportingContent = {
                            Text(
                                track.artist.ifBlank { strings.unknownArtist },
                                style = type.bodyMedium,
                                color = support,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        trailingContent = when {
                            current -> {
                                { Icon(if (playing) AppIcons.GraphicEq else AppIcons.Pause, contentDescription = null, tint = content) }
                            }
                            textBudget >= 260.dp && track.duration > 0 -> {
                                {
                                    Text(
                                        formatPlaybackDuration(track.duration),
                                        style = type.labelMedium.copy(fontFeatureSettings = "tnum"),
                                        color = support,
                                    )
                                }
                            }
                            else -> null
                        },
                    ) {
                        Text(
                            text = track.title.ifBlank { strings.unknownSong },
                            style = if (current) type.titleMediumEmphasized else type.titleMedium,
                            color = content,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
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
        icon = if (expired) AppIcons.Lock else AppIcons.Person,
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
    val support = if (error) scheme.onErrorContainer else scheme.onSurfaceVariant
    Surface(
        modifier = modifier.fillMaxWidth(), shape = MaterialTheme.shapes.largeIncreased,
        color = if (error) scheme.errorContainer else scheme.surfaceContainerHigh, contentColor = foreground,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().homeControl().padding(20.dp)) {
            val inline = maxWidth >= 560.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val details: @Composable (Modifier) -> Unit = { slot ->
                Column(slot.semantics { if (error) liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = if (error) scheme.error else scheme.secondary,
                            contentColor = if (error) scheme.onError else scheme.onSecondary,
                            modifier = Modifier.size(40.dp),
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
                            }
                        }
                        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                    }
                    if (!message.isNullOrBlank() && message != title) Text(
                        message, style = MaterialTheme.typography.bodyMedium, color = support,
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
            if (inline) {
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    details(Modifier.weight(1f))
                    button()
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    details(Modifier.fillMaxWidth())
                    button()
                }
            }
        }
    }
}

/** A dedicated route (recognition) reached from the feed, not a second action on a track row. */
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
        color = scheme.surfaceContainerHigh, contentColor = scheme.onSurface, shape = MaterialTheme.shapes.extraLarge,
    ) {
        Row(
            Modifier.padding(horizontal = 14.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                shape = CircleShape, color = scheme.secondaryContainer, contentColor = scheme.onSecondaryContainer,
                modifier = Modifier.size(48.dp),
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Icon(AppIcons.Mic, contentDescription = null, modifier = Modifier.size(24.dp))
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(strings.songRecognition, style = MaterialTheme.typography.titleMediumEmphasized)
                Text(
                    strings.songRecognitionCardHint, style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                )
            }
            Icon(AppIcons.KeyboardArrowRight, contentDescription = null, tint = scheme.onSurfaceVariant)
        }
    }
}
