package com.leejlredstar.redefinencm.kmp.util

import android.graphics.Bitmap
import android.os.Build
import androidx.palette.graphics.Palette
import coil3.BitmapImage
import coil3.Image
import java.util.WeakHashMap
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val PALETTE_SAMPLE_AREA = 128 * 128
private val paletteCacheLock = Any()
private val paletteCache = WeakHashMap<Bitmap, MutableMap<Int, Long?>>()

actual fun themeColorFromCoilImage(image: Image, preferStyle: Int): Long? {
    val sourceBitmap = (image as? BitmapImage)?.bitmap ?: return null
    synchronized(paletteCacheLock) {
        paletteCache[sourceBitmap]?.let { styles ->
            if (styles.containsKey(preferStyle)) return styles[preferStyle]
        }
    }

    val extracted = try {
        val (sampleBitmap, shouldRecycle) = createPaletteSample(sourceBitmap)
        try {
            val palette = Palette.from(sampleBitmap).generate()
            palette.themeColor(preferStyle)
        } finally {
            if (shouldRecycle && !sampleBitmap.isRecycled) sampleBitmap.recycle()
        }
    } catch (_: Exception) {
        null
    }
    cachePaletteResult(sourceBitmap, preferStyle, extracted)
    return extracted
}

internal actual fun artworkBackdropSwatches(image: Image): List<Long> {
    val bitmap = (image as? BitmapImage)?.bitmap ?: return emptyList()
    return try {
        val (sample, shouldRecycle) = createPaletteSample(bitmap)
        try {
            val primary = Palette.from(sample).generate().themeColor(preferStyle = 1)
            artworkBackdropSwatches(primary, sample.width, sample.height, sample::getPixel)
        } finally {
            if (shouldRecycle && !sample.isRecycled) sample.recycle()
        }
    } catch (_: Exception) {
        emptyList()
    }
}

private fun Palette.themeColor(preferStyle: Int): Long? {
    val muted = mutedSwatch?.rgb
    val vibrant = vibrantSwatch?.rgb
    val dominant = dominantSwatch?.rgb
    val rgb = when (preferStyle) {
        1 -> vibrant ?: muted ?: dominant
        2 -> dominant ?: vibrant ?: muted
        else -> muted ?: vibrant ?: dominant
    }
    return rgb?.let { 0xFF000000L or (it.toLong() and 0xFFFFFF) }
}

private fun cachePaletteResult(bitmap: Bitmap, preferStyle: Int, color: Long?) {
    synchronized(paletteCacheLock) {
        paletteCache.getOrPut(bitmap) { mutableMapOf() }[preferStyle] = color
    }
}

private fun createPaletteSample(source: Bitmap): Pair<Bitmap, Boolean> {
    val softwareSource = if (
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && source.config == Bitmap.Config.HARDWARE
    ) {
        source.copy(Bitmap.Config.ARGB_8888, false) ?: return source to false
    } else {
        source
    }

    val area = softwareSource.width.toLong() * softwareSource.height.toLong()
    if (area <= PALETTE_SAMPLE_AREA || softwareSource.width <= 0 || softwareSource.height <= 0) {
        return softwareSource to (softwareSource !== source)
    }

    val scale = sqrt(PALETTE_SAMPLE_AREA.toDouble() / area.toDouble())
    val width = (softwareSource.width * scale).roundToInt().coerceAtLeast(1)
    val height = (softwareSource.height * scale).roundToInt().coerceAtLeast(1)
    val sample = Bitmap.createScaledBitmap(softwareSource, width, height, true)
    if (softwareSource !== source && !softwareSource.isRecycled) softwareSource.recycle()
    return sample to (sample !== source)
}
