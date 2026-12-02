package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import coil3.SingletonImageLoader
import coil3.compose.LocalPlatformContext
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.leejlredstar.redefinencm.kmp.util.artworkBackdropSwatches
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Null while the image loads; empty if neither the local nor the remote cover yields colors. */
@Composable
internal fun rememberAmllBackdropSwatches(artworkUri: String?, fallbackUri: String? = null): List<Color>? {
    val primary = artworkUri?.takeIf(String::isNotBlank)
    val fallback = fallbackUri?.takeIf { it.isNotBlank() && it != primary }
    val context = LocalPlatformContext.current
    val loader = SingletonImageLoader.get(context)
    val result = remember(loader, primary, fallback) {
        mutableStateOf(
            if (primary == null && fallback == null) emptyList() else BackdropSwatchCache[primary ?: fallback],
        )
    }
    var swatches by result
    LaunchedEffect(loader, primary, fallback) {
        if (swatches != null) return@LaunchedEffect
        for (uri in listOfNotNull(primary, fallback)) {
            val cached = BackdropSwatchCache[uri]
            if (cached != null) {
                swatches = cached
                return@LaunchedEffect
            }
            // The background needs colors, not a second full-resolution copy of the cover.
            val request = ImageRequest.Builder(context).data(uri).size(128).build()
            val image = (loader.execute(request) as? SuccessResult)?.image ?: continue
            val extracted = withContext(Dispatchers.Default) { artworkBackdropSwatches(image).map { Color(it) } }
            if (extracted.isEmpty()) continue
            // Cache under the successful URI, never under a local file that failed to load.
            BackdropSwatchCache.put(uri, extracted)
            swatches = extracted
            return@LaunchedEffect
        }
        swatches = emptyList()
    }
    return swatches
}

/** While the next cover loads, keep the old colors instead of flashing the neutral fallback. */
@Composable
internal fun rememberDisplayedAmllSwatches(swatches: List<Color>?): List<Color> {
    var last by remember { mutableStateOf(emptyList<Color>()) }
    SideEffect { if (swatches != null) last = swatches }
    return swatches ?: last
}

/** Small UI-thread cache shared by both routes and the outgoing/incoming sides of a song blend. */
private object BackdropSwatchCache {
    private const val MaxEntries = 64
    private val entries = LinkedHashMap<String, List<Color>>()

    operator fun get(uri: String?): List<Color>? = entries[uri]

    fun put(uri: String, swatches: List<Color>) {
        entries.remove(uri)
        entries[uri] = swatches
        if (entries.size > MaxEntries) entries.remove(entries.keys.first())
    }
}
