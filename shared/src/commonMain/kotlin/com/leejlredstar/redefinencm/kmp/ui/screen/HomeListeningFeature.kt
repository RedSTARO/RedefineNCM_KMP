package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveCacheHint
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import com.leejlredstar.redefinencm.kmp.ui.theme.artworkColorScheme
import com.leejlredstar.redefinencm.kmp.ui.theme.rememberArtworkAccent
import kotlin.math.roundToInt

/** One two-part record jacket: not a clickable card with buttons nested inside it. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun HomeListeningFeature(
    tracks: List<MediaInfo>,
    fromCache: Boolean,
    refreshing: Boolean,
    short: Boolean,
    onPrimary: () -> Unit,
    onBrowse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val daily = tracks.isNotEmpty()
    val cover = remember(tracks) { tracks.firstNotNullOfOrNull { it.artworkUri.takeIf(String::isNotBlank) } }
    val interaction = remember { MutableInteractionSource() }
    // This is a content colour, not a brand colour: either the printed insert or the jacket
    // illustration which is actually visible when there is no insert. Leave the app chrome alone.
    val accent = rememberArtworkAccent(cover, fallback = PressingSleeveInk, label = "homeSleeveInk")
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val ink = remember(accent.color, dark) { artworkColorScheme(accent.color, dark) }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val readableWidth = maxWidth / LocalDensity.current.fontScale.coerceAtLeast(1f)
        val spread = readableWidth >= 560.dp
        val bannerHeight = if (short) 96.dp else (maxWidth * 0.45f).coerceIn(112.dp, 188.dp)
        val large = readableWidth >= 840.dp && !short
        val inset = when { large -> 36.dp; spread -> 24.dp; else -> 20.dp }
        // Two plates of one jacket: generous outside corners, small corners at the fold.
        val corner = if (short) 20.dp else 32.dp
        val fold = 4.dp
        val labelFrame = if (spread) RoundedCornerShape(corner, fold, fold, corner)
            else RoundedCornerShape(fold, fold, corner, corner)
        val artFrame = if (spread) RoundedCornerShape(fold, corner, corner, fold)
            else RoundedCornerShape(corner, corner, fold, fold)
        val type = MaterialTheme.typography
        val copy: @Composable (Modifier) -> Unit = { frame ->
            Column(
                frame.clip(labelFrame).background(ink.primaryContainer)
                    .heightIn(min = if (spread && !short) 248.dp else 0.dp)
                    .homeControl().padding(horizontal = inset, vertical = if (short) 14.dp else inset),
                verticalArrangement = Arrangement.Center,
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (daily) AppIcons.Album else AppIcons.GraphicEq, null, Modifier.size(18.dp), tint = ink.onPrimaryContainer)
                    Text(
                        if (daily) strings.neteaseCloudMusic else strings.homeSoundDiscovery,
                        style = type.labelLargeEmphasized, color = ink.onPrimaryContainer,
                    )
                }
                Spacer(Modifier.height(if (short) 4.dp else 8.dp))
                Text(
                    if (daily) strings.dailyPicks else strings.songRecognition,
                    style = when {
                        large -> type.displayLargeEmphasized
                        readableWidth < 260.dp || short -> type.headlineLargeEmphasized
                        spread -> type.displayMediumEmphasized
                        else -> type.displaySmallEmphasized
                    },
                    color = ink.onPrimaryContainer, modifier = Modifier.semantics { heading() },
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    when {
                        !daily -> strings.songRecognitionCardHint
                        fromCache -> strings.songCount(tracks.size)
                        else -> strings.dailyPicksSongCount(tracks.size)
                    },
                    color = ink.onPrimaryContainer, style = type.bodyLarge,
                )
                Spacer(Modifier.height(if (short) 8.dp else 16.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically,
                ) {
                    val buttonHeight = if (spread && !short) ButtonDefaults.MediumContainerHeight else 48.dp
                    Button(
                        onClick = onPrimary, modifier = Modifier.heightIn(min = buttonHeight),
                        interactionSource = interaction, shapes = ButtonDefaults.shapesFor(buttonHeight),
                        colors = ButtonDefaults.buttonColors(containerColor = ink.primary, contentColor = ink.onPrimary),
                        contentPadding = ButtonDefaults.contentPaddingFor(buttonHeight, hasStartIcon = true),
                    ) {
                        Icon(if (daily) AppIcons.PlayArrow else AppIcons.Mic, null, Modifier.size(ButtonDefaults.iconSizeFor(buttonHeight)))
                        Spacer(Modifier.width(ButtonDefaults.iconSpacingFor(buttonHeight)))
                        Text(if (daily) strings.playAll else strings.recognitionIdentifySong, style = type.labelLargeEmphasized)
                    }
                    if (daily) TextButton(
                        onClick = onBrowse, shapes = ButtonDefaults.shapes(),
                        colors = ButtonDefaults.textButtonColors(contentColor = ink.onPrimaryContainer),
                    ) {
                        Text(strings.browseDailyPicks, style = type.labelLarge)
                        Icon(AppIcons.KeyboardArrowRight, null, Modifier.size(18.dp))
                    }
                }
            }
        }
        val art: @Composable (Modifier) -> Unit = { frame ->
            HomePressingArt(
                cover = cover, interactionSource = interaction, onImageLoaded = accent.extract,
                modifier = frame.clip(artFrame).testTag("home-feature-artwork"),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (spread) {
                // Measure the type at its final width first. The illustration then takes *that*
                // height, including an extra title line or action row, without an intrinsic pass
                // through FlowRow/Coil or a fixed height that could clip scaled text.
                Layout(content = { copy(Modifier); art(Modifier) }, modifier = Modifier.fillMaxWidth()) { children, constraints ->
                    val gap = 4.dp.roundToPx()
                    val available = (constraints.maxWidth - gap).coerceAtLeast(0)
                    val copyWidth = (available * 0.52f).roundToInt()
                    val details = children[0].measure(Constraints(minWidth = copyWidth, maxWidth = copyWidth))
                    val plate = children[1].measure(Constraints.fixed(available - copyWidth, details.height))
                    layout(constraints.maxWidth, details.height) {
                        details.placeRelative(0, 0)
                        plate.placeRelative(copyWidth + gap, 0)
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    art(Modifier.fillMaxWidth().height(bannerHeight))
                    copy(Modifier.fillMaxWidth())
                }
            }
            if (fromCache) ExpressiveCacheHint(isRefreshing = refreshing, modifier = Modifier.homeControl())
        }
    }
}
