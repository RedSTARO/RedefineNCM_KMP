package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import com.leejlredstar.amll.compose.AmllBackground
import com.leejlredstar.redefinencm.kmp.getPlatform
import com.leejlredstar.redefinencm.kmp.ui.component.NativeDynamicCoverLayer

/**
 * Optional video for the dedicated lyric route. The caller supplies the viewport bounds and the
 * current track's opt-in URL. The palette must be opaque and use the supplied modifier: it covers
 * the native interop cutout until video is ready. Only the palette fades, not the video or lyrics.
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun AmllBackdropVideo(
    mediaId: String?,
    occurrence: Long,
    url: String?,
    androidPresentation: Boolean,
    isActive: Boolean,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    palette: @Composable (modifier: Modifier, videoReady: Boolean) -> Unit,
) {
    val videoUrl = if (mediaId != null && isActive && !reducedMotion) {
        url?.trim()?.takeIf(String::isNotEmpty)
    } else {
        null
    }
    var hasFrame by remember(mediaId, occurrence, videoUrl) { mutableStateOf(false) }
    // Each reveal starts opaque. An unavailable source drops the animation and restores the
    // palette immediately instead of fading in over an empty surface (or the previous track).
    val paletteFade = if (videoUrl != null && hasFrame) {
        val fade = remember(mediaId, occurrence, videoUrl) { Animatable(1f) }
        val motion = MaterialTheme.motionScheme
        LaunchedEffect(fade, motion) { fade.animateTo(0f, motion.slowEffectsSpec()) }
        fade
    } else {
        null
    }

    Box(modifier) {
        if (videoUrl != null) {
            val isUIKitUnderlay = remember { getPlatform().let { it.isMobile && !it.isAndroid } }
            key(mediaId, occurrence, videoUrl) {
                AmllBackground(
                    artworkUri = null,
                    fallbackArtworkUri = null,
                    dynamicCoverUrl = videoUrl,
                    playDynamicCover = true,
                    androidPresentation = androidPresentation,
                    reducedMotion = reducedMotion,
                    onArtworkLoaded = {},
                    modifier = Modifier.matchParentSize(),
                    dynamicCoverLayer = { source, play, _, artworkModifier ->
                        NativeDynamicCoverLayer(
                            url = source,
                            play = play,
                            showBadge = false,
                            // The host fades the palette off a fully opaque video frame.
                            reducedMotion = true,
                            onVisibilityChanged = { hasFrame = it },
                            // UIKitView punches through to an AVPlayerLayer below the Compose
                            // canvas. A Compose BlurEffect isolates that cutout and cannot blur
                            // UIKit's pixels, so use the bounded view with AMLL's scrim instead.
                            modifier = if (isUIKitUnderlay) Modifier.fillMaxSize() else artworkModifier,
                        )
                    },
                )
            }
        }
        palette(Modifier.matchParentSize().graphicsLayer { alpha = paletteFade?.value ?: 1f }, hasFrame)
    }
}
