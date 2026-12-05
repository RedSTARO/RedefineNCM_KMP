package com.leejlredstar.redefinencm.kmp.ui.amll

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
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
import com.leejlredstar.redefinencm.kmp.util.materialArtworkSeedsFromCoilImage
import com.materialkolor.hct.Hct
import com.materialkolor.palettes.TonalPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
internal data class AmllArtworkPalette(
    val accent: Color?,
    val backdrop: AmllBackdropColors,
    val hasArtwork: Boolean = true,
)

private val FloorTones = listOf(22, 19, 16, 17, 21)
private const val FloorChroma = 15.0
private const val PatchChroma = 26.0

private val NeutralArtwork = buildAmllArtworkPalette(emptyList())
private val FallbackArtwork = NeutralArtwork.copy(
    hasArtwork = false,
    backdrop = NeutralArtwork.backdrop.copy(patches = List(AmllBackdropPatches.size) { Color.Transparent }),
)

internal fun amllArtworkPalette(seeds: List<Int>): AmllArtworkPalette =
    if (seeds.isEmpty()) NeutralArtwork else buildAmllArtworkPalette(seeds)

private fun buildAmllArtworkPalette(seeds: List<Int>): AmllArtworkPalette {
    val source = seeds.map { Hct.fromInt(it) }
    val dominant = source.firstOrNull()
    // These are backdrop shades, not UI roles. In particular, never use a generated tertiary
    // hue here: even a wholly blue cover can get a violet tertiary from SchemeContent.
    // A single-color cover gets separate patches of its own hue at different tones.
    fun shade(index: Int, tone: Int, chroma: Double): Color =
        (source.getOrNull(index) ?: dominant).backdropTone(tone, chroma)
    return AmllArtworkPalette(
        accent = seeds.firstOrNull()?.let { Color(it) },
        backdrop = AmllBackdropColors(
            floor = FloorTones.mapIndexed { i, tone -> shade(i, tone, FloorChroma) },
            patches = AmllBackdropPatches.mapIndexed { i, patch -> shade(i, patch.tone, PatchChroma) },
        ),
    )
}

private fun Hct?.backdropTone(tone: Int, chromaLimit: Double): Color = Color(
    TonalPalette.fromHueAndChroma(this?.hue ?: 0.0, this?.chroma?.coerceAtMost(chromaLimit) ?: 0.0).tone(tone),
)

/** Null while the current cover loads. Missing or achromatic artwork has a neutral palette. */
@Composable
internal fun rememberAmllArtworkPalette(artworkUri: String?, fallbackUri: String? = null): AmllArtworkPalette? {
    val primary = artworkUri?.takeIf(String::isNotBlank)
    val fallback = fallbackUri?.takeIf { it.isNotBlank() && it != primary }
    val context = LocalPlatformContext.current
    val loader = SingletonImageLoader.get(context)
    var palette by remember(loader, primary, fallback) {
        val uri = primary ?: fallback
        mutableStateOf(if (uri == null) FallbackArtwork else BackdropPaletteCache[uri])
    }
    LaunchedEffect(loader, primary, fallback) {
        if (palette != null) return@LaunchedEffect
        for (uri in listOfNotNull(primary, fallback)) {
            val cached = BackdropPaletteCache[uri]
            if (cached != null) {
                palette = cached
                return@LaunchedEffect
            }
            // The background needs colors, not a second full-resolution copy of the cover.
            val request = ImageRequest.Builder(context).data(uri).size(128).build()
            val image = (loader.execute(request) as? SuccessResult)?.image ?: continue
            val extracted = withContext(Dispatchers.Default) {
                materialArtworkSeedsFromCoilImage(image)?.let(::amllArtworkPalette)
            } ?: continue
            // Cache under the successful URI, never under a local file that failed to load.
            BackdropPaletteCache.put(uri, extracted)
            palette = extracted
            return@LaunchedEffect
        }
        palette = FallbackArtwork
    }
    return palette
}

/** While the next cover loads, keep the old colors instead of flashing the neutral fallback. */
@Composable
internal fun rememberDisplayedAmllPalette(palette: AmllArtworkPalette?): AmllArtworkPalette {
    var last by remember { mutableStateOf(FallbackArtwork) }
    SideEffect { if (palette != null) last = palette }
    return palette ?: last
}

/** Small UI-thread cache shared by both routes and the outgoing/incoming sides of a song blend. */
private object BackdropPaletteCache {
    private const val MaxEntries = 64
    private val entries = LinkedHashMap<String, AmllArtworkPalette>()

    operator fun get(uri: String): AmllArtworkPalette? = entries[uri]

    fun put(uri: String, palette: AmllArtworkPalette) {
        entries.remove(uri)
        entries[uri] = palette
        if (entries.size > MaxEntries) entries.remove(entries.keys.first())
    }
}
