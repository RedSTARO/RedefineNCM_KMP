package com.leejlredstar.redefinencm.kmp.util

import coil3.Image

/** A second, visibly distinct hue present in the cover, or null on essentially single-hue art. */
internal const val CONTRASTING_ARTWORK_SWATCH = 3

/**
 * 从 Coil 加载结果中提取专辑主题色（原版 ImageParser.imageThemeColor 的 KMP 版）。
 *
 * @param preferStyle 0=muted，1=vibrant，2=dominant，3=contrasting swatch
 * @return 0xAARRGGBB；null 表示图像类型不支持或提取失败（调用方保持默认色）
 *
 * - Android actual：androidx.palette（muted → vibrant → dominant 回退链，与原版相同）
 * - JVM / iOS / Web actual：Skia bitmap + 共享 RGB555 Palette 式量化器
 */
expect fun themeColorFromCoilImage(image: Image, preferStyle: Int = 0): Long?
