package com.leejlredstar.redefinencm.kmp.util

import coil3.Image

/**
 * 从 Coil 加载结果中提取专辑主题色（原版 ImageParser.imageThemeColor 的 KMP 版）。
 *
 * @param preferStyle 0=muted，1=vibrant，2=dominant
 * @return 0xAARRGGBB；null 表示图像类型不支持或提取失败（调用方保持默认色）
 *
 * - Android actual：androidx.palette（muted → vibrant → dominant 回退链，与原版相同）
 * - JVM / iOS / Web actual：Skia bitmap + 共享 RGB555 Palette 式量化器
 */
expect fun themeColorFromCoilImage(image: Image, preferStyle: Int = 0): Long?

/** Material 3 seed candidates from a Coil bitmap, or null if no pixels could be sampled. */
internal expect fun materialArtworkSeedsFromCoilImage(image: Image): List<Int>?
