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
import com.materialkolor.dynamiccolor.ColorSpec
import com.materialkolor.hct.Hct
import com.materialkolor.palettes.TonalPalette
import com.materialkolor.scheme.SchemeContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Immutable
internal data class AmllArtworkPalette(
    val accent: Color?,
    val backdrop: AmllBackdropColors,
    val hasArtwork: Boolean = true,
)

private val NeutralArtwork = TonalPalette.fromHueAndChroma(0.0, 0.0).let { neutral ->
    AmllArtworkPalette(accent = null, backdrop = backdropColors(neutral, neutral, neutral, neutral))
}
private val FallbackArtwork = NeutralArtwork.copy(hasArtwork = false)

internal fun amllArtworkPalette(seeds: List<Int>): AmllArtworkPalette {
    val seed = seeds.firstOrNull() ?: return NeutralArtwork
    val scheme = SchemeContent(
        sourceColorHct = Hct.fromInt(seed),
        isDark = true,
        contrastLevel = 0.0,
        specVersion = ColorSpec.SpecVersion.SPEC_2021,
    )
    fun coverPalette(index: Int): TonalPalette? = seeds.getOrNull(index)?.let { TonalPalette.fromInt(it) }
    val secondary = coverPalette(1)
    return AmllArtworkPalette(
        accent = Color(seed),
        backdrop = backdropColors(
            neutral = scheme.neutralVariantPalette,
            primary = scheme.primaryPalette,
            secondary = secondary ?: scheme.tertiaryPalette,
            tertiary = coverPalette(2) ?: if (secondary == null) scheme.secondaryPalette else scheme.tertiaryPalette,
            fourth = coverPalette(3),
            fifth = coverPalette(4),
        ),
    )
}

private fun backdropColors(
    neutral: TonalPalette,
    primary: TonalPalette,
    secondary: TonalPalette,
    tertiary: TonalPalette,
    fourth: TonalPalette? = null,
    fifth: TonalPalette? = null,
): AmllBackdropColors {
    // Keep the horizontal layout's cooler top and warmer cover-side wash where the palette allows.
    fun coolness(palette: TonalPalette): Float = Color(palette.tone(32)).let { it.blue - it.red }
    val (cool, warm) = if (coolness(primary) >= coolness(secondary)) primary to secondary else secondary to primary
    // These gradient tones are app choices, not standard Material roles. They keep the white
    // lyric and transport foreground readable even when the cover is very bright.
    return AmllBackdropColors(
        base = Color(neutral.tone(20)),
        washes = listOf(
            Color(cool.tone(34)),
            Color(warm.tone(30)),
            Color(tertiary.tone(32)),
            fourth?.tone(28)?.let { Color(it) } ?: Color.Transparent,
            fifth?.tone(32)?.let { Color(it) } ?: Color.Transparent,
        ),
    )
}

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
