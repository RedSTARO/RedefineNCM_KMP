package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.InMemoryPlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.TransitionBlend
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SongTransitionRecoveryTest {
    private val pair = listOf("a", "b").map { MediaInfo(it, it, "Test", duration = 180_000L) }

    private suspend fun TestScope.withPair(
        analyzer: TrackAnalyzer,
        blend: MutableStateFlow<TransitionBlend?> = MutableStateFlow(null),
        check: suspend (SongTransitionCoordinator, InMemoryPlatformPlayer, List<TransitionPlan>) -> Unit,
    ) {
        val node = "transition-recovery-${UUID.randomUUID()}"
        val settings = PlatformSettings(node)
        settings.setString(SettingKeys.SONG_TRANSITION_MODE, SongTransitionMode.SMART.wireValue)
        val base = InMemoryPlatformPlayer(scope = backgroundScope)
        val armed = mutableListOf<TransitionPlan>()
        val player = object : PlatformPlayer by base {
            override val transitionBlend = blend
            override val transitionCapability = TransitionCapability.TEMPO_MATCHED
            override fun armTransition(plan: TransitionPlan) { armed += plan }
        }
        base.restoreQueue(pair, 0, 0)
        val coordinator = SongTransitionCoordinator(player, analyzer, settings, StandardTestDispatcher(testScheduler))
        try {
            runCurrent()
            check(coordinator, base, armed)
        } finally {
            coordinator.close()
            base.release()
            Preferences.userRoot().node(node).removeNode()
        }
    }

    @Test
    fun recoveringTheModelUpgradesTheCurrentPairWithoutTouchingPlayback() = runTest {
        // Sixteen beats fit in each 8s window. The test model places them at 120 BPM, starting
        // at the window's first real frame (the first six model frames are left padding).
        val model = object : BeatActivationModel {
            override val accelerator = InferenceAccelerator.GPU
            override val deviceLabel = "test GPU"
            override fun close() = Unit
            override suspend fun infer(spectrogram: FloatArray) = FloatArray(BEAT_MODEL_CHUNK_FRAMES * 2).apply {
                for (beat in 0 until 16) {
                    val i = (BEAT_MODEL_BORDER_FRAMES + beat * 25) * 2
                    this[i] = 1f
                    if (beat % 4 == 0) this[i + 1] = 1f
                }
            }
        }
        val samples = FloatArray(BeatModelFeatures.SAMPLE_RATE_HZ * 8) { 0.25f }
        var loads = 0
        var decodes = 0
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ ->
                decodes++
                DecodedTrackEnds(180_000L, AnalysisWindow(0, samples), AnalysisWindow(172_000L, samples))
            },
            AnalysisUrlResolver { "url" },
            BeatModelLoader {
                if (++loads == 1) BeatModelAvailability.Unavailable("download offline", retryable = true)
                else BeatModelAvailability.Ready(model)
            }, StandardTestDispatcher(testScheduler),
        )
        withPair(analyzer) { coordinator, base, armed ->
            assertEquals(TransitionKind.CROSSFADE, armed.last().kind)
            assertEquals(2, decodes)
            val occurrence = base.playbackOccurrence.value
            assertTrue(coordinator.probeAccelerator() is BeatAcceleratorState.Ready)
            runCurrent()
            assertEquals(TransitionKind.BEAT_MATCHED, armed.last().kind)
            assertEquals(occurrence, base.playbackOccurrence.value)
            assertEquals(4, decodes)

            var before = armed.size
            base.setQueue(pair, 0) // same IDs, same index and same duration, new selection
            runCurrent()
            assertTrue(armed.size > before)
            before = armed.size
            base.setShuffleEnabled(true) // two entries: the same current and next, order unchanged
            runCurrent()
            assertTrue(armed.size > before)
            assertEquals(TransitionKind.BEAT_MATCHED, armed.last().kind)
            assertEquals(4, decodes, "Reselecting or shuffling must reuse the upgraded pair")
            before = armed.size
            base.seekTo(1_000)
            runCurrent()
            assertEquals(before, armed.size, "Position updates aren't a reason to redo beat analysis")
        }
    }

    @Test
    fun lastObservedOverlapIgnoresPlansZeroProgressAndRepeatedTicks() = runTest {
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ -> null }, AnalysisUrlResolver { null },
            UnavailableBeatModelLoader("test"), StandardTestDispatcher(testScheduler),
        )
        val blend = MutableStateFlow<TransitionBlend?>(null)
        withPair(analyzer, blend) { coordinator, _, armed ->
            val fade = armed.last()
            assertEquals(TransitionKind.CROSSFADE, fade.kind)
            assertNull(coordinator.lastObservedOverlap.value, "Arming alone isn't playback")
            val seen = mutableListOf<TransitionKind?>()
            backgroundScope.launch { coordinator.lastObservedOverlap.toList(seen) }
            runCurrent()

            fun report(plan: TransitionPlan, elapsedMs: Long) {
                blend.value = TransitionBlend(pair[0], pair[1], plan, elapsedMs)
                runCurrent()
            }
            // The active overlap can differ from the plan that is currently armed.
            val beat = fade.copy(kind = TransitionKind.BEAT_MATCHED)
            report(beat, 0L)
            assertEquals(listOf<TransitionKind?>(null), seen)
            report(beat, 1L)
            report(beat, 50L)
            blend.value = null // Ended or abandoned: keep the observation without claiming completion.
            runCurrent()
            assertEquals(TransitionKind.BEAT_MATCHED, coordinator.lastObservedOverlap.value)
            report(fade, 0L)
            assertEquals(TransitionKind.BEAT_MATCHED, coordinator.lastObservedOverlap.value)
            report(fade, 1L)
            report(fade, 50L)
            assertEquals(listOf(null, TransitionKind.BEAT_MATCHED, TransitionKind.CROSSFADE), seen)
        }
    }

    @Test
    fun pendingAnalysisArmsAFallbackAndAnUnresolvedSourceHasItsOwnFinalReason() = runTest {
        val lookup = CompletableDeferred<Unit>()
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ -> null },
            AnalysisUrlResolver { media -> lookup.await(); if (media.id == "b") null else "url" },
            UnavailableBeatModelLoader("test"), StandardTestDispatcher(testScheduler),
        )
        withPair(analyzer) { coordinator, _, armed ->
            assertEquals(TransitionPlanReason.ANALYSIS_PENDING, coordinator.lastPlan.value?.reason)
            assertEquals(TransitionKind.CROSSFADE, armed.single().kind)
            lookup.complete(Unit)
            runCurrent()
            assertEquals(TransitionPlanReason.NO_ANALYSIS_SOURCE, coordinator.lastPlan.value?.reason)
            assertEquals(TransitionKind.CROSSFADE, armed.last().kind)
        }
    }
}
