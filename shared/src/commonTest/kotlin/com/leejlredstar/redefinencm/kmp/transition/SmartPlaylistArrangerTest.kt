package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SmartPlaylistArrangerTest {
    private fun track(id: String, duration: Long = 120_000, album: String = id) =
        MediaInfo(id, id, "fixture", albumTitle = album, duration = duration)

    private fun measured(track: MediaInfo, headBpm: Double, tailBpm: Double = headBpm): TrackAnalysis {
        val duration = 120_000L
        fun end(at: Long, bpm: Double) = SectionAnalysis(
            at, at + 45_000, EnergyProfile(at, List(900) { -12f }),
            BeatGrid(at.toDouble(), 60_000 / bpm, 4, 0, 0.9, 0.9), null, BeatGridSource.LOCAL_RHYTHM,
        )
        return TrackAnalysis(track.id, duration, end(0, headBpm), end(75_000, tailBpm), beatAccelerator = null)
    }

    @Test
    fun directedEndWindowsImproveTheOrderWithoutDroppingOrChangingOccurrences() {
        val a = track("a", duration = 0)
        val short = track("short", duration = 8_000)
        val b = track("b")
        val c = track("c")
        // A's opening 94 BPM is not its ending 120 BPM. B in turn can lead into C at 133.
        val input = listOf(a, short, c, b, short.copy(sourceId = "second"))
        val analysis = listOf(measured(a, 94.0, 120.0), measured(b, 121.0, 133.0), measured(c, 133.0, 155.0))
            .associateBy(TrackAnalysis::mediaId)
        val order = SmartPlaylistArranger.arrange(input, analysis)
        assertEquals(listOf(a, b, c, input[1], input[4]), order.occurrenceIndices.map(input::get))
        assertEquals(0, order.originalConfirmedPairs)
        assertEquals(2, order.confirmedPairs)
        assertEquals(4, order.totalPairs)
        assertEquals(listOf(a, short, c, b, short.copy(sourceId = "second")), input)
    }

    @Test
    fun catalogTempoCanImproveAnEstimateButNeverMakesAMeasuredMatch() {
        val a = track("a")
        val unknown = track("unknown")
        val b = track("b")
        val tracks = listOf(a, unknown, b)
        val hints = mapOf(a.id to PlaylistMixHint(120.0), b.id to PlaylistMixHint(121.0))
        val hinted = SmartPlaylistArranger.arrange(tracks, emptyMap(), hints)
        assertEquals(listOf(0, 2, 1), hinted.occurrenceIndices)
        assertEquals(1, hinted.estimatedPairs)
        assertEquals(0, hinted.confirmedPairs)
        val different = listOf(measured(a, 94.0), measured(b, 121.0)).associateBy(TrackAnalysis::mediaId)
        val actual = SmartPlaylistArranger.arrange(tracks, different, hints)
        assertEquals(0, actual.estimatedPairs)
        assertEquals(tracks.indices.toList(), actual.occurrenceIndices)
        val sameAlbum = b.copy(albumTitle = a.albumTitle)
        val continuous = listOf(measured(a, 120.0), measured(sameAlbum, 121.0)).associateBy(TrackAnalysis::mediaId)
        assertEquals(0, SmartPlaylistArranger.arrange(listOf(a, unknown, sameAlbum), continuous, hints).confirmedPairs)
    }

    @Test
    fun noEvidenceIsStableEvenWithRepeatedSongsAndLargeLists() {
        val tracks = List(3_000) { track("${it % 500}") }
        val order = SmartPlaylistArranger.arrange(tracks, emptyMap(), mapOf("1" to PlaylistMixHint(Double.NaN)))
        assertEquals(tracks.indices.toList(), order.occurrenceIndices)
        assertEquals(tracks.size - 1, order.totalPairs)
        assertEquals(0, order.estimatedPairs)
        assertTrue(order.confirmedPairs >= order.originalConfirmedPairs)
    }
}
