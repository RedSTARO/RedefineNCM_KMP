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
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import com.leejlredstar.redefinencm.kmp.util.materialArtworkSeedsFromCoilImage
import com.materialkolor.hct.Hct
import com.materialkolor.palettes.TonalPalette
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
internal fun rememberAmllArtworkPalette(
    artworkUri: String?,
    fallbackUri: String? = null,
    selection: AmllArtworkSelection? = null,
): AmllArtworkPalette? {
    val candidates = remember(artworkUri, fallbackUri, selection) {
        listOfNotNull(artworkUri, fallbackUri).filter(String::isNotBlank).distinct()
            .map { amllArtworkKey(it, selection) }
    }
    val context = LocalPlatformContext.current
    val loader = SingletonImageLoader.get(context)
    var palette by remember(loader, selection?.occurrence, candidates) {
        val first = candidates.firstOrNull()
        mutableStateOf(if (first == null) FallbackArtwork else paletteCache.peek(first))
    }
    LaunchedEffect(loader, selection?.occurrence, candidates) {
        palette = paletteCache.load(candidates) { cover ->
            // Local sidecars can be replaced in place. Avoid reusing Coil pixels keyed only by URI;
            // the small palette cache already reuses their colors for the current selection.
            val request = ImageRequest.Builder(context).data(cover.uri).size(128).apply {
                if (cover.local) {
                    memoryCachePolicy(CachePolicy.DISABLED)
                    diskCachePolicy(CachePolicy.DISABLED)
                }
            }.build()
            val image = (loader.execute(request) as? SuccessResult)?.image ?: return@load null
            withContext(Dispatchers.Default) {
                materialArtworkSeedsFromCoilImage(image)?.let(::amllArtworkPalette)
            }
        } ?: FallbackArtwork
    }
    return palette
}

/** While the next cover loads, keep the old colors instead of flashing the neutral fallback. */
@Composable
internal fun rememberDisplayedAmllPalette(palette: AmllArtworkPalette?, keepWhileLoading: Boolean): AmllArtworkPalette {
    var last by remember { mutableStateOf(FallbackArtwork) }
    SideEffect { if (palette != null) last = palette }
    return palette ?: if (keepWhileLoading) last else FallbackArtwork
}

internal data class AmllArtworkSelection(val occurrence: Long, val revision: Long = 0L)

internal data class AmllArtworkKey(val uri: String, val local: Boolean, val selection: AmllArtworkSelection?)

internal fun amllArtworkKey(uri: String, selection: AmllArtworkSelection?): AmllArtworkKey {
    val local = uri.startsWith("file:") || uri.startsWith("content:") || uri.startsWith("blob:")
    return AmllArtworkKey(uri, local, selection.takeIf { local })
}

private val paletteCache = BackdropPaletteCache()

/** Small UI-thread cache shared by both routes and the outgoing/incoming sides of a song blend. */
internal class BackdropPaletteCache {
    private val entries = LinkedHashMap<AmllArtworkKey, AmllArtworkPalette>()

    // Read only in composition. Access order and insertions are updated by the effect.
    fun peek(key: AmllArtworkKey): AmllArtworkPalette? = entries[key]

    suspend fun load(
        candidates: List<AmllArtworkKey>,
        extract: suspend (AmllArtworkKey) -> AmllArtworkPalette?,
    ): AmllArtworkPalette? {
        for (key in candidates) {
            currentCoroutineContext().ensureActive()
            val palette = entries.remove(key) ?: try {
                extract(key)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            } ?: continue
            currentCoroutineContext().ensureActive()
            // Don't cache an unversioned local URI (e.g. a blend's non-current side), or store
            // a fallback result under the failed primary key.
            if (!key.local || key.selection != null) {
                entries[key] = palette
                if (entries.size > 64) entries.remove(entries.keys.first())
            }
            return palette
        }
        return null
    }
}
