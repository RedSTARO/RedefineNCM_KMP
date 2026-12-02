package com.leejlredstar.redefinencm.kmp.ui.screen

import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import java.awt.BasicStroke
import java.awt.Color
import java.awt.RenderingHints
import java.awt.geom.Path2D
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Fictional records, not an exported account, cache, or player queue. No track has a stream URI. */
internal object HomeFeedFixtures {
    val directory = File("build/tmp/home-design-covers")
    val report = File("build/reports/home-design")

    // A flat ink also makes a good screenshot probe: the cover has actually been painted if both
    // the sky and the water appear inside the sleeve. A decoded image alone doesn't prove that.
    const val SKY = 0xED925E
    const val WATER = 0x266967

    val records: HomeFeedState by lazy {
        directory.mkdirs()
        val palettes = listOf(
            intArrayOf(SKY, 0xFFE7B3, 0x99545B, WATER, 0x153D46),
            intArrayOf(0x8CBEC2, 0xF8EDD0, 0x66809A, 0x514D78, 0x333C5A),
            intArrayOf(0xD5C2E0, 0xFFCFB1, 0xB36E8E, 0x7D546C, 0x47354E),
            intArrayOf(0xE7CC88, 0xFFF3C5, 0xAF9458, 0x4B7974, 0x234D58),
        )
        val covers = palettes.mapIndexed { index, inks ->
            val file = directory.resolve("print-${index + 1}.png")
            drawPrint(file, inks, index)
            // Relative paths avoid URI escaping and Windows drive-letter interpretation. Gradle's
            // :shared:jvmTest runs from :shared (as do the project's other source-reading tests).
            file.invariantSeparatorsPath
        }
        val tracks = listOf(
            MediaInfo("fixture-tide", "潮汐慢行", "Juniper Field", artworkUri = covers[0], duration = 193_000),
            MediaInfo("fixture-air", "Paper Air", "北岸 North Pier", artworkUri = covers[1], duration = 227_000),
            MediaInfo("fixture-rain", "雨后放映室", "Cloud Signals", artworkUri = covers[2], duration = 176_000),
            MediaInfo("fixture-dusk", "Last Ferry Home", "坡岸", artworkUri = covers[3], duration = 242_000),
        )
        HomeFeedState(
            nickname = "Lin",
            tracks = tracks,
            playlists = listOf(
                HomePlaylist(601, "海岸手记", covers[1], 128_400),
                HomePlaylist(602, "Petal Radio", covers[2], 46_200),
                HomePlaylist(603, "日落公路", covers[3], 91_000),
                HomePlaylist(604, "Late Tide", covers[0], 28_600),
                HomePlaylist(605, "放慢一些 · Slow Hours", covers[2], 29_000),
            ),
            currentId = tracks[1].id,
            playing = true,
        )
    }

    /** Four small, original five-ink prints. No OS fonts, external or commercial assets. */
    private fun drawPrint(file: File, inks: IntArray, edition: Int) {
        val image = BufferedImage(256, 256, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
            fun ink(i: Int) { g.color = Color(inks[i]) }
            fun disc(i: Int, x: Int, y: Int, dia: Int) { ink(i); g.fillOval(x, y, dia, dia) }
            fun shape(i: Int, vararg xy: Int) {
                ink(i)
                g.fill(Path2D.Float().apply {
                    moveTo(xy[0].toDouble(), xy[1].toDouble())
                    for (k in 2 until xy.size step 2) lineTo(xy[k].toDouble(), xy[k + 1].toDouble())
                    closePath()
                })
            }
            ink(0); g.fillRect(0, 0, 256, 256)
            when (edition) {
                0 -> { // A ferry's view back to shore: sun, distant headland and tidal flats.
                    disc(1, 116, 32, 87)
                    shape(2, 0, 132, 38, 119, 80, 137, 151, 95, 222, 127, 256, 115, 256, 256, 0, 256)
                    shape(4, 0, 103, 54, 132, 71, 129, 125, 151, 256, 171, 256, 256, 0, 256)
                    shape(3, 0, 149, 58, 157, 155, 150, 256, 152, 256, 256, 0, 256)
                    ink(1); g.stroke = BasicStroke(2f)
                    repeat(5) { i -> g.drawLine(104 + i * 4, 157 + i * 5, 153 - i * 3, 157 + i * 5) }
                    shape(4, 0, 211, 43, 199, 90, 213, 128, 222, 170, 220, 219, 239, 256, 242, 256, 256, 0, 256)
                }
                1 -> { // A folded-paper lighthouse above a bank of fog.
                    disc(1, 143, 32, 76)
                    shape(2, 0, 135, 76, 108, 145, 133, 256, 103, 256, 256, 0, 256)
                    shape(3, 0, 151, 89, 166, 256, 143, 256, 256, 0, 256)
                    shape(4, 96, 205, 112, 81, 135, 81, 148, 205)
                    shape(1, 111, 86, 123, 81, 128, 205, 96, 205)
                    shape(4, 104, 80, 124, 60, 143, 80)
                    ink(4); g.fillArc(-80, 192, 290, 125, 0, 180)
                }
                2 -> { // A flower drawn on a circle grid.
                    disc(3, 25, 26, 206)
                    disc(2, 75, 39, 100); disc(2, 121, 85, 100)
                    disc(2, 75, 131, 100); disc(2, 29, 85, 100)
                    disc(1, 94, 103, 63); disc(4, 115, 124, 21)
                }
                else -> { // An open road through a pair of cut-paper hills.
                    disc(1, 38, 30, 76)
                    shape(2, 0, 163, 112, 83, 201, 155, 256, 93, 256, 256, 0, 256)
                    shape(3, 0, 180, 72, 131, 150, 155, 212, 122, 256, 139, 256, 256, 0, 256)
                    shape(1, 132, 154, 157, 154, 118, 181, 206, 217, 232, 256, 94, 256, 155, 218, 91, 184)
                }
            }
        } finally {
            g.dispose()
        }
        check(ImageIO.write(image, "png", file))
    }
}
