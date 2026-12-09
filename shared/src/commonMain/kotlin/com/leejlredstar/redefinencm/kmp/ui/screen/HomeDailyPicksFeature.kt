package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveArtwork
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveCacheHint
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import com.leejlredstar.redefinencm.kmp.ui.theme.artworkColorScheme
import com.leejlredstar.redefinencm.kmp.ui.theme.rememberArtworkAccent
import kotlin.math.roundToInt

/**
 * For You's opening feature: the Daily Picks record collection.
 *
 * Material 3 Expressive gives a page one high-emphasis block, not a wall of equal cards. The
 * artwork is the visual anchor (a real cover, never a printed stand-in), the title carries the
 * page's largest type, and a single filled action leads into playback. The copy sits directly on
 * the page surface, and only the cover and its accent tint this block: no tonal plate turns the
 * feature into a second page background.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun HomeDailyPicksFeature(
    tracks: List<MediaInfo>,
    fromCache: Boolean,
    refreshing: Boolean,
    short: Boolean,
    onPrimary: () -> Unit,
    onBrowse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (tracks.isEmpty()) {
        HomeRecognitionFeature(short = short, onIdentify = onPrimary, modifier = modifier)
        return
    }
    val cover = remember(tracks) { tracks.firstNotNullOfOrNull { it.artworkUri.takeIf(String::isNotBlank) } }
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    val subtitle = if (fromCache) strings.songCount(tracks.size) else strings.dailyPicksSongCount(tracks.size)
    // This block represents the Daily Picks collection, so it takes that collection's own cover
    // palette for its accent and primary action. The page and every other collection keep the
    // app scheme (the cover that is playing); only the feature is tinted by what it shows.
    val accent = rememberArtworkAccent(cover, fallback = scheme.primary, label = "homeFeatureInk")
    val dark = scheme.surface.luminance() < 0.5f
    val ink = remember(accent.color, dark) { artworkColorScheme(accent.color, dark) }

    BoxWithConstraints(modifier.fillMaxWidth()) {
        val paneWidth = maxWidth
        val scale = LocalDensity.current.fontScale.coerceAtLeast(1f)
        val readableWidth = paneWidth / scale
        // A pane with room for both halves is a spread: cover beside the copy. This is also the
        // short-window answer, where a stacked cover would push the actions off screen.
        val spread = readableWidth >= (if (short) 480.dp else 560.dp)
        val corner = if (readableWidth >= 840.dp) 32.dp else 28.dp
        val frame = RoundedCornerShape(corner)
        val titleStyle = when {
            short -> type.headlineSmallEmphasized
            spread -> type.displayMediumEmphasized
            else -> type.displaySmallEmphasized
        }
        val copy: @Composable (Modifier) -> Unit = { slot ->
            Column(slot.homeControl(), verticalArrangement = Arrangement.Center) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(AppIcons.Album, contentDescription = null, modifier = Modifier.size(18.dp), tint = ink.primary)
                    Text(
                        text = strings.neteaseCloudMusic,
                        style = type.labelLargeEmphasized,
                        color = ink.primary,
                    )
                }
                Spacer(Modifier.height(if (short) 4.dp else 8.dp))
                Text(
                    text = strings.dailyPicks,
                    style = titleStyle,
                    color = scheme.onSurface,
                    modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(4.dp))
                Text(text = subtitle, style = type.bodyLarge, color = scheme.onSurfaceVariant)
                Spacer(Modifier.height(if (short) 12.dp else 20.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    val buttonHeight = if (spread && !short) ButtonDefaults.MediumContainerHeight else 48.dp
                    Button(
                        onClick = onPrimary,
                        modifier = Modifier.heightIn(min = buttonHeight),
                        shapes = ButtonDefaults.shapesFor(buttonHeight),
                        colors = ButtonDefaults.buttonColors(containerColor = ink.primary, contentColor = ink.onPrimary),
                        contentPadding = ButtonDefaults.contentPaddingFor(buttonHeight, hasStartIcon = true),
                    ) {
                        Icon(
                            AppIcons.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(ButtonDefaults.iconSizeFor(buttonHeight)),
                        )
                        Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(buttonHeight)))
                        Text(strings.playAll, style = type.labelLargeEmphasized)
                    }
                    TextButton(
                        onClick = onBrowse, shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.textButtonColors(contentColor = ink.primary),
                    ) {
                        Text(strings.browseDailyPicks, style = type.labelLarge)
                        Icon(AppIcons.KeyboardArrowRight, contentDescription = null, modifier = Modifier.size(18.dp))
                    }
                }
            }
        }
        val artwork: @Composable (Modifier) -> Unit = { slot ->
            ExpressiveArtwork(
                model = cover,
                contentDescription = null,
                modifier = slot.testTag("home-feature-artwork"),
                shape = frame,
                containerColor = scheme.primaryContainer,
                contentColor = scheme.onPrimaryContainer,
                placeholderIcon = AppIcons.Album,
                placeholderIconSize = 56.dp,
                onImageLoaded = accent.extract,
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(if (short) 12.dp else 16.dp)) {
            if (spread) {
                // Measure the copy at its final width first; the cover then takes a height that
                // suits both, so a wrapped subtitle or a scaled font never clips either half.
                Layout(content = { copy(Modifier); artwork(Modifier) }, modifier = Modifier.fillMaxWidth()) { children, constraints ->
                    val gap = (if (short) 20.dp else 32.dp).roundToPx()
                    val available = (constraints.maxWidth - gap).coerceAtLeast(0)
                    val copyWidth = (available * if (short) 0.58f else 0.53f).roundToInt()
                    val details = children[0].measure(Constraints(minWidth = copyWidth, maxWidth = copyWidth))
                    val artWidth = available - copyWidth
                    val minimum = if (short) 140.dp.roundToPx() else (artWidth * 0.66f).roundToInt().coerceIn(
                        220.dp.roundToPx(),
                        360.dp.roundToPx(),
                    )
                    val artHeight = maxOf(details.height, minimum)
                    val plate = children[1].measure(Constraints.fixed(artWidth, artHeight))
                    val rowHeight = maxOf(details.height, artHeight)
                    layout(constraints.maxWidth, rowHeight) {
                        // Cover first, then its copy: the two halves read as one record header.
                        plate.placeRelative(0, (rowHeight - artHeight) / 2)
                        details.placeRelative(artWidth + gap, (rowHeight - details.height) / 2)
                    }
                }
            } else {
                val imageHeight = (paneWidth * 0.56f).coerceIn(168.dp, 300.dp)
                artwork(Modifier.fillMaxWidth().height(imageHeight))
                copy(Modifier.fillMaxWidth())
            }
            if (fromCache) ExpressiveCacheHint(isRefreshing = refreshing, modifier = Modifier.homeControl())
        }
    }
}

/**
 * The feature when Daily Picks has nothing playable: song recognition. A solo tonal panel, not a
 * blank cover frame with a button underneath, so the page still opens with a purposeful action.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HomeRecognitionFeature(short: Boolean, onIdentify: () -> Unit, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Surface(
        modifier = modifier.fillMaxWidth().homeControl(),
        shape = MaterialTheme.shapes.extraLarge,
        color = scheme.secondaryContainer,
        contentColor = scheme.onSecondaryContainer,
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = if (short) 20.dp else 28.dp)) {
            val inline = maxWidth >= 480.dp && !short
            val widePanel = maxWidth >= 640.dp && !short
            val mark: @Composable () -> Unit = {
                Surface(
                    modifier = Modifier.size(64.dp),
                    shape = CircleShape,
                    color = scheme.secondary,
                    contentColor = scheme.onSecondary,
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Icon(AppIcons.Mic, contentDescription = null, modifier = Modifier.size(30.dp))
                    }
                }
            }
            val copy: @Composable (Modifier) -> Unit = { slot ->
                Column(slot, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = strings.homeSoundDiscovery,
                        style = type.labelLargeEmphasized,
                        color = scheme.onSecondaryContainer,
                    )
                    Text(
                        text = strings.songRecognition,
                        style = if (inline) type.headlineMediumEmphasized else type.headlineSmallEmphasized,
                        modifier = Modifier.semantics { heading() },
                    )
                    Text(
                        text = strings.songRecognitionCardHint,
                        style = type.bodyMedium,
                        color = scheme.onSecondaryContainer,
                    )
                }
            }
            val identify: @Composable () -> Unit = {
                Button(onClick = onIdentify, shapes = ButtonDefaults.shapes()) {
                    Icon(AppIcons.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(strings.recognitionIdentifySong, style = type.labelLargeEmphasized)
                }
            }
            when {
                widePanel -> Row(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    mark()
                    copy(Modifier.weight(1f))
                    identify()
                }
                inline -> Row(
                    horizontalArrangement = Arrangement.spacedBy(24.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    mark()
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        copy(Modifier.fillMaxWidth())
                        identify()
                    }
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    mark()
                    copy(Modifier.fillMaxWidth())
                    identify()
                }
            }
        }
    }
}
