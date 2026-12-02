package com.leejlredstar.redefinencm.kmp.transition

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TransitionPlannerTest {

    private val loud = -12f
    private val silent = EnergyProfile.SILENCE_FLOOR_DB

    /** A section whose level is [loud] between [audibleFromMs] and [audibleUntilMs], silent elsewhere. */
    private fun energy(startMs: Long, endMs: Long, audibleFromMs: Long = startMs, audibleUntilMs: Long = endMs) =
        EnergyProfile(
            startMs = startMs,
            levelsDb = List(((endMs - startMs) / EnergyProfile.FRAME_MS).toInt()) { i ->
                val t = startMs + i * EnergyProfile.FRAME_MS
                if (t in audibleFromMs until audibleUntilMs) loud else silent
            },
        )

    private fun grid(bpm: Double, anchorMs: Double = 0.0, confidence: Double = 0.9) =
        BeatGrid(anchorMs, 60_000.0 / bpm, 4, 0, confidence, 0.9)

    private val cMajor = MusicalKey(0, minor = false, strength = 0.8)
    private val fSharpMajor = MusicalKey(6, minor = false, strength = 0.8)

    private fun analysis(
        id: String,
        durationMs: Long,
        headGrid: BeatGrid? = null,
        tailGrid: BeatGrid? = null,
        headAudibleFrom: Long = 0L,
        tailAudibleUntil: Long = durationMs,
        key: MusicalKey? = cMajor,
    ): TrackAnalysis {
        val tailStart = durationMs - TrackAnalysis.SECTION_MS
        return TrackAnalysis(
            mediaId = id,
            durationMs = durationMs,
            head = SectionAnalysis(0, TrackAnalysis.SECTION_MS, energy(0, TrackAnalysis.SECTION_MS, headAudibleFrom), headGrid, key),
            tail = SectionAnalysis(
                tailStart,
                durationMs,
                energy(tailStart, durationMs, audibleUntilMs = tailAudibleUntil),
                tailGrid,
                key,
            ),
            beatAccelerator = InferenceAccelerator.GPU,
        )
    }

    private fun plan(
        outgoing: TrackAnalysis?,
        incoming: TrackAnalysis?,
        mode: SongTransitionMode = SongTransitionMode.SMART,
        capability: TransitionCapability = TransitionCapability.TEMPO_MATCHED,
        outDuration: Long = 200_000L,
        inDuration: Long = 180_000L,
        outAlbum: String = "A",
        inAlbum: String = "B",
        analysisStatus: TransitionAnalysisStatus = TransitionAnalysisStatus.FINISHED,
    ) = TransitionPlanner.plan(
        outgoingMediaId = "out",
        outgoingAlbum = outAlbum,
        outgoingDurationMs = outDuration,
        outgoing = outgoing,
        incomingMediaId = "in",
        incomingAlbum = inAlbum,
        incomingDurationMs = inDuration,
        incoming = incoming,
        mode = mode,
        crossfadeSeconds = 6,
        capability = capability,
        analysisStatus = analysisStatus,
    )

    @Test
    fun explainsWhenNothingIsPlanned() {
        assertEquals(PlannedTransition(null, TransitionPlanReason.OFF), plan(null, null, mode = SongTransitionMode.OFF))
        assertEquals(
            PlannedTransition(null, TransitionPlanReason.UNSUPPORTED),
            plan(null, null, capability = TransitionCapability.NONE),
        )
        val short = PlannedTransition(null, TransitionPlanReason.TRACK_TOO_SHORT)
        assertEquals(short, plan(null, null, outDuration = 20_000L))
        assertEquals(short, plan(null, null, inDuration = 20_000L))
        assertEquals(PlannedTransition(null, TransitionPlanReason.DURATION_UNKNOWN), plan(null, null, outDuration = 0L))
    }

    @Test
    fun sameFallbackPlanDistinguishesPendingMissingSourceAndFailedAnalysis() {
        val pending = plan(null, null, analysisStatus = TransitionAnalysisStatus.PENDING)
        val noSource = plan(null, null, analysisStatus = TransitionAnalysisStatus.NO_SOURCE)
        val failed = plan(null, null)
        assertEquals(TransitionKind.CROSSFADE, assertNotNull(pending.plan).kind)
        assertEquals(pending.plan, noSource.plan)
        assertEquals(pending.plan, failed.plan)
        assertEquals(TransitionPlanReason.ANALYSIS_PENDING, pending.reason)
        assertEquals(TransitionPlanReason.NO_ANALYSIS_SOURCE, noSource.reason)
        assertEquals(TransitionPlanReason.ANALYSIS_INCOMPLETE, failed.reason)
    }

    @Test
    fun crossfadeEndsAtTheTrackEnd() {
        val result = plan(null, null, mode = SongTransitionMode.CROSSFADE)
        assertEquals(TransitionPlanReason.FIXED_CROSSFADE, result.reason)
        val p = assertNotNull(result.plan)
        assertEquals(TransitionKind.CROSSFADE, p.kind)
        assertEquals(6_000L, p.overlapMs)
        assertEquals(194_000L, p.startMs)
        assertEquals(0L, p.incomingEntryMs)
        assertEquals(1.0, p.outgoingRate)
    }

    @Test
    fun matchingTempiBlendOnTheBeat() {
        val out = analysis("out", 200_000L, tailGrid = grid(124.0, anchorMs = 155_000.0))
        val inc = analysis("in", 180_000L, headGrid = grid(120.0, anchorMs = 400.0), headAudibleFrom = 400L)
        val result = plan(out, inc)
        assertEquals(TransitionPlanReason.BEAT_MATCHED, result.reason)
        val p = assertNotNull(result.plan)
        assertEquals(TransitionKind.BEAT_MATCHED, p.kind)
        // The outgoing track is slowed to the incoming tempo.
        assertTrue(abs(p.outgoingRate - 120.0 / 124.0) < 1e-9)
        // Eight bars at 120 BPM is 16 s of blend.
        assertEquals(16_000L, p.overlapMs)
        // It starts on an outgoing downbeat and enters the incoming track on its first downbeat.
        val outBar = 4 * 60_000.0 / 124.0
        val barsFromAnchor = (p.startMs - 155_000.0) / outBar
        assertTrue(abs(barsFromAnchor - kotlin.math.round(barsFromAnchor)) < 0.01)
        assertEquals(400L, p.incomingEntryMs)
        // The outgoing track is silent before its end, and the ramp precedes the blend.
        assertTrue(p.outgoingEndMs <= 200_000L)
        assertTrue(p.rampStartMs < p.startMs)
        assertEquals(8_000L, p.swapAfterMs)
        // Screens move on the incoming beat: 500 ms, four to the bar, from the entry downbeat.
        val beat = assertNotNull(p.incomingBeat)
        assertEquals(500.0, beat.periodMs, 1e-9)
        assertEquals(4, beat.beatsPerBar)
        assertEquals(400.0, beat.downbeatMs, 1e-9)
        assertEquals(0.0, beat.beatsAt(p.incomingEntryMs.toDouble()), 1e-9)
    }

    @Test
    fun clashingKeysShortenTheBeatMatchedBlend() {
        val out = analysis("out", 200_000L, tailGrid = grid(120.0, anchorMs = 155_000.0), key = cMajor)
        val inc = analysis("in", 180_000L, headGrid = grid(120.0), key = fSharpMajor)
        val p = assertNotNull(plan(out, inc).plan)
        assertEquals(TransitionKind.BEAT_MATCHED, p.kind)
        assertEquals(8_000L, p.overlapMs)
        assertEquals(1.0, p.outgoingRate)
        assertEquals(p.startMs, p.rampStartMs)
    }

    @Test
    fun distantTempiFallBackToACrossfadeTrimmedToTheMusic() {
        val out = analysis("out", 200_000L, tailGrid = grid(140.0, anchorMs = 155_000.0), tailAudibleUntil = 195_000L)
        val inc = analysis("in", 180_000L, headGrid = grid(100.0), headAudibleFrom = 2_000L)
        val result = plan(out, inc)
        assertEquals(TransitionPlanReason.BEATS_UNSUITABLE, result.reason)
        val p = assertNotNull(result.plan)
        assertEquals(TransitionKind.CROSSFADE, p.kind)
        // Two tempi that are not matched share no beat to move on.
        assertNull(p.incomingBeat)
        // The blend ends where the music ends, not at the silent end of the file.
        assertTrue(p.outgoingEndMs <= 195_000L)
        assertTrue(p.incomingEntryMs >= 2_000L)
    }

    @Test
    fun withoutTempoControlBeatsAreNotMatched() {
        val out = analysis("out", 200_000L, tailGrid = grid(124.0, anchorMs = 155_000.0))
        val inc = analysis("in", 180_000L, headGrid = grid(120.0))
        val result = plan(out, inc, capability = TransitionCapability.CROSSFADE)
        assertEquals(TransitionPlanReason.FIXED_TEMPO, result.reason)
        val p = assertNotNull(result.plan)
        assertEquals(TransitionKind.CROSSFADE, p.kind)
        assertEquals(1.0, p.outgoingRate)
    }

    @Test
    fun crossfadeFitsOnlyTheTimeRemainingAfterALateEntry() {
        val late = analysis("in", 35_000, headAudibleFrom = 34_000)
        val p = assertNotNull(plan(analysis("out", 200_000), late, inDuration = 35_000).plan)
        assertEquals(late.head?.energy?.firstAudibleMs(), p.incomingEntryMs)
        assertEquals(35_000L - p.incomingEntryMs, p.overlapMs)
        val tooLate = analysis("in", 35_000, headAudibleFrom = 34_950)
        assertNull(plan(analysis("out", 200_000), tooLate, inDuration = 35_000).plan)
    }

    @Test
    fun silenceAndTripleMeterNeverSetABeatTimedEntry() {
        val out = analysis("out", 200_000, tailGrid = grid(120.0, 155_000.0))
        val silence = analysis("in", 180_000, headGrid = grid(120.0, 400.0), headAudibleFrom = 180_000)
        val triple = analysis("in", 180_000, headGrid = grid(120.0, 400.0).copy(beatsPerBar = 3))
        for (incoming in listOf(silence, triple)) {
            val p = assertNotNull(plan(out, incoming).plan)
            assertEquals(TransitionKind.CROSSFADE, p.kind)
            assertEquals(0L, p.incomingEntryMs)
            assertNull(p.incomingBeat)
        }
    }

    @Test
    fun aContinuousAlbumIsLeftGapless() {
        val out = analysis("out", 200_000L)
        val inc = analysis("in", 180_000L)
        assertEquals(
            PlannedTransition(null, TransitionPlanReason.CONTINUOUS_ALBUM),
            plan(out, inc, outAlbum = "Live", inAlbum = "Live"),
        )
        // The same pair from different albums still blends.
        assertNotNull(plan(out, inc, outAlbum = "Live", inAlbum = "Studio").plan)
    }

    @Test
    fun silentOrEmptyEdgesDoNotProveAlbumContinuity() {
        val out = analysis("out", 200_000L)
        val inc = analysis("in", 180_000L)
        val silentOut = analysis("out", 200_000L, tailAudibleUntil = 0L)
        val silentIn = analysis("in", 180_000L, headAudibleFrom = 180_000L)
        val emptyIn = inc.copy(head = assertNotNull(inc.head).copy(energy = EnergyProfile(0, emptyList())))
        for ((a, b) in listOf(silentOut to inc, out to silentIn, out to emptyIn)) {
            val result = plan(a, b, outAlbum = "Live", inAlbum = "Live")
            assertEquals(TransitionKind.CROSSFADE, assertNotNull(result.plan).kind)
        }
    }

    @Test
    fun analysisOfAPreviewOrFailedTailSeekCannotCutTheSongShort() {
        val out = analysis("out", 200_000L, headGrid = grid(120.0))
        val inc = analysis("in", 180_000L, headGrid = grid(120.0))
        // The decoder returned [0, 45s] again as the tail of the 200s playback copy.
        val result = plan(out.copy(tail = out.head), inc, outAlbum = "Live", inAlbum = "Live")
        assertEquals(TransitionPlanReason.ANALYSIS_INCOMPLETE, result.reason)
        val fallback = assertNotNull(result.plan)
        assertEquals(TransitionKind.CROSSFADE, fallback.kind)
        assertEquals(200_000L, fallback.outgoingEndMs)

        // A different-length incoming copy cannot supply the entry beat or album boundary either.
        val preview = analysis("in", 45_000L, headGrid = grid(120.0), headAudibleFrom = 5_000L)
        val other = plan(out, preview, inDuration = 180_000L)
        assertEquals(TransitionPlanReason.ANALYSIS_INCOMPLETE, other.reason)
        assertEquals(0L, assertNotNull(other.plan).incomingEntryMs)
    }

    @Test
    fun smallDurationDifferencesStillAllowBeatMatching() {
        val out = analysis("out", 200_000L, tailGrid = grid(120.0))
        val inc = analysis("in", 180_000L, headGrid = grid(120.0))
        val result = plan(out, inc, outDuration = 200_250L, inDuration = 179_750L)
        assertEquals(TransitionPlanReason.BEAT_MATCHED, result.reason)
    }

    @Test
    fun noBeatModelIsNotReportedAsTwoAnalyzedSongsWithUnsuitableBeats() {
        val out = analysis("out", 200_000L)
        val inc = analysis("in", 180_000L)
        assertEquals(TransitionPlanReason.BEATS_UNSUITABLE, plan(out, inc).reason)
        assertEquals(TransitionPlanReason.ANALYSIS_INCOMPLETE, plan(out.copy(beatAccelerator = null), inc).reason)
    }

    @Test
    fun matchedLocalRhythmIsNotReportedAsModelInferenceAndDifferentMetersDoNotMix() {
        val outgoing = analysis("out", 200_000L, tailGrid = grid(120.0))
        val local = outgoing.copy(beatAccelerator = null, tail = outgoing.tail!!.copy(gridSource = BeatGridSource.LOCAL_RHYTHM))
        val incoming = analysis("in", 180_000L, headGrid = grid(122.0))
        val matched = plan(local, incoming)
        assertEquals(TransitionKind.BEAT_MATCHED, assertNotNull(matched.plan).kind)
        assertEquals(TransitionPlanReason.LOCAL_RHYTHM_MATCHED, matched.reason)
        val waltz = incoming.copy(head = incoming.head!!.copy(grid = grid(122.0).copy(beatsPerBar = 3)))
        val incompatible = plan(local, waltz)
        assertEquals(TransitionKind.CROSSFADE, assertNotNull(incompatible.plan).kind)
        assertEquals(TransitionPlanReason.BEATS_UNSUITABLE, incompatible.reason)
    }

    @Test
    fun rampIsLinearInOutgoingMediaTime() {
        val p = TransitionPlan("a", "b", TransitionKind.BEAT_MATCHED, 10_000L, 12_000L, 0L, 8_000L, 0.96, 4_000L)
        assertEquals(1.0, p.outgoingRateAt(9_000L))
        assertTrue(abs(p.outgoingRateAt(11_000L) - 0.98) < 1e-9)
        assertEquals(0.96, p.outgoingRateAt(12_000L))
        val start = p.gainsAt(0L)
        val middle = p.gainsAt(4_000L)
        val end = p.gainsAt(8_000L)
        assertEquals(1f, start.outgoing)
        assertEquals(0f, start.incoming)
        // Equal power: the squared gains sum to one throughout.
        assertTrue(abs(middle.outgoing * middle.outgoing + middle.incoming * middle.incoming - 1f) < 1e-6)
        assertTrue(end.outgoing < 1e-6)
    }
}
