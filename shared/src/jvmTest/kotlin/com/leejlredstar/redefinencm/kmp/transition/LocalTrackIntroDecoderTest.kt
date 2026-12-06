package com.leejlredstar.redefinencm.kmp.transition

import java.io.ByteArrayInputStream
import java.nio.file.Files
import javax.sound.sampled.AudioFileFormat
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioInputStream
import javax.sound.sampled.AudioSystem
import kotlinx.coroutines.test.runTest
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class LocalTrackIntroDecoderTest {
    @Test
    fun readsOnlyTheLocalWavIntroAndMeasuresItsTempo() = runTest {
        val rate = BeatModelFeatures.SAMPLE_RATE_HZ
        val file = Files.createTempFile("amll-tempo", ".wav").toFile()
        try {
            val decoder = FfmpegTrackEndsDecoder()
            for (bpm in listOf(72.0, 150.0, null)) {
                val samples = pcmGroove(bpm, seconds = 32)
                val pcm = ByteArray(samples.size * 2)
                for (i in samples.indices) {
                    val sample = (samples[i].coerceIn(-1f, 1f) * 32_767).roundToInt()
                    pcm[i * 2] = sample.toByte()
                    pcm[i * 2 + 1] = (sample shr 8).toByte()
                }
                val format = AudioFormat(rate.toFloat(), 16, 1, true, false)
                AudioInputStream(ByteArrayInputStream(pcm), format, samples.size.toLong()).use {
                    AudioSystem.write(it, AudioFileFormat.Type.WAVE, file)
                }
                val intro = assertNotNull(decoder.decodeLocalIntro(file.toURI().toString(), 24_000L))
                assertEquals(0L, intro.startMs)
                assertEquals(rate * 24, intro.samples.size)
                val measured = estimateLocalIntroBpm(intro)
                if (bpm == null) assertNull(measured)
                else assertEquals(bpm, assertNotNull(measured), 0.5)
            }
        } finally {
            file.delete()
        }
    }
}
