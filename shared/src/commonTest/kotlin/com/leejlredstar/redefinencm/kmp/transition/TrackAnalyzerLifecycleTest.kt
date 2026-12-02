package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class TrackAnalyzerLifecycleTest {
    private fun media(id: String) = MediaInfo(id, id, "Test", duration = 180_000)
    private fun decoded() = DecodedTrackEnds(180_000, null, null)

    @Test
    fun theLastCancelledWaiterStopsAnUnneededDecode() = runTest {
        val gate = CompletableDeferred<Unit>()
        var running = false
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ ->
                running = true
                try { gate.await(); decoded() } finally { running = false }
            },
            AnalysisUrlResolver { "test-url" }, UnavailableBeatModelLoader("test"),
            StandardTestDispatcher(testScheduler),
        )
        val waiter = launch { analyzer.analyze(media("one")) }
        try {
            runCurrent()
            assertTrue(running)
            waiter.cancel()
            runCurrent()
            assertFalse(running)
        } finally {
            waiter.cancel()
            gate.complete(Unit)
            runCurrent()
        }
    }

    @Test
    fun cancellingOneWaiterKeepsTheSharedDecodeForTheOther() = runTest {
        val gate = CompletableDeferred<Unit>()
        var running = false
        var decodes = 0
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ ->
                decodes++
                running = true
                try { gate.await(); decoded() } finally { running = false }
            },
            AnalysisUrlResolver { "test-url" }, UnavailableBeatModelLoader("test"),
            StandardTestDispatcher(testScheduler),
        )
        val first = async { analyzer.analyze(media("one")) }
        val second = async { analyzer.analyze(media("one")) }
        try {
            runCurrent()
            first.cancel()
            runCurrent()
            assertTrue(running)
            assertEquals(1, decodes)
            gate.complete(Unit)
            runCurrent()
            assertNotNull(second.await())
            assertNotNull(analyzer.analyze(media("one")))
            assertEquals(1, decodes)
        } finally {
            first.cancel()
            second.cancel()
            gate.complete(Unit)
            runCurrent()
        }
    }

    @Test
    fun distinctRequestsCannotStartAnUnboundedNumberOfDecoders() = runTest {
        val gate = CompletableDeferred<Unit>()
        var active = 0
        var maximum = 0
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ ->
                active++
                maximum = maxOf(maximum, active)
                try { gate.await(); decoded() } finally { active-- }
            },
            AnalysisUrlResolver { "test-url" }, UnavailableBeatModelLoader("test"),
            StandardTestDispatcher(testScheduler),
        )
        val waiters = List(8) { index -> launch { analyzer.analyze(media(index.toString())) } }
        try {
            runCurrent()
            assertEquals(2, active)
            gate.complete(Unit)
            runCurrent()
            waiters.forEach { it.join() }
            assertEquals(2, maximum)
            assertEquals(0, active)
        } finally {
            waiters.forEach { it.cancel() }
            gate.complete(Unit)
            runCurrent()
        }
    }

    private fun window(start: Long) = AnalysisWindow(start, FloatArray(2_205) { 0.25f })

    private class TestModel(val run: suspend () -> FloatArray) : BeatActivationModel {
        override val accelerator = InferenceAccelerator.GPU
        override val deviceLabel = "test GPU"
        var calls = 0
        var closes = 0
        override suspend fun infer(spectrogram: FloatArray): FloatArray { calls++; return run() }
        override fun close() { closes++ }
    }

    @Test
    fun aDriverFailureKeepsTheEnergyAndAllowsTheSameTrackToUpgrade() = runTest {
        val broken = TestModel { error("device lost") }
        val recovered = TestModel { FloatArray(BEAT_MODEL_CHUNK_FRAMES * 2) }
        var loads = 0
        var decodes = 0
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ ->
                decodes++
                DecodedTrackEnds(180_000, window(0), window(179_900))
            },
            AnalysisUrlResolver { "url" },
            BeatModelLoader { BeatModelAvailability.Ready(if (++loads == 1) broken else recovered) },
            StandardTestDispatcher(testScheduler),
        )
        val track = media("one")
        val fallback = assertNotNull(analyzer.analyze(track))
        assertEquals(0L, fallback.head?.energy?.firstAudibleMs())
        assertEquals(180_000L, fallback.tail?.energy?.lastAudibleEndMs())
        assertNull(fallback.beatAccelerator)
        assertEquals(1, broken.calls)
        assertEquals(1, broken.closes)
        assertTrue((analyzer.accelerator.value as BeatAcceleratorState.Unavailable).retryable)
        assertEquals(fallback, analyzer.analyze(track))
        assertEquals(1, loads)
        assertEquals(1, decodes)

        assertTrue(analyzer.prepareModel() is BeatAcceleratorState.Ready)
        val upgraded = assertNotNull(analyzer.analyze(track))
        assertEquals(InferenceAccelerator.GPU, upgraded.beatAccelerator)
        assertNull(upgraded.head?.grid) // the model ran but found no beats: a cache hit, not a failure
        assertEquals(upgraded, analyzer.analyze(track))
        assertEquals(2, decodes)
        assertEquals(2, recovered.calls)
    }

    @Test
    fun aCancelledInferenceNeitherRetiresTheModelNorCachesPartialAnalysis() = runTest {
        var cancel = true
        val model = TestModel {
            if (cancel) throw CancellationException("test cancelled")
            FloatArray(BEAT_MODEL_CHUNK_FRAMES * 2)
        }
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ -> DecodedTrackEnds(180_000, window(0), null) },
            AnalysisUrlResolver { "url" }, BeatModelLoader { BeatModelAvailability.Ready(model) },
            StandardTestDispatcher(testScheduler),
        )
        val track = media("one")
        assertFailsWith<CancellationException> { analyzer.analyze(track) }
        assertNull(analyzer.cached(track.id))
        assertEquals(0, model.closes)
        cancel = false
        assertEquals(InferenceAccelerator.GPU, analyzer.analyze(track)?.beatAccelerator)
        assertEquals(2, model.calls)
    }

    @Test
    fun failureCooldownKeepsTheDifferenceBetweenNoUrlAndNoDecodedAudio() = runTest {
        var resolutions = 0
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ -> null },
            AnalysisUrlResolver { resolutions++; if (it.id == "missing") null else "url" },
            UnavailableBeatModelLoader("test"), StandardTestDispatcher(testScheduler),
        )
        repeat(2) {
            assertEquals(AnalysisOutcome(null, noSource = true), analyzer.analyzeOutcome(media("missing")))
            assertEquals(AnalysisOutcome(null), analyzer.analyzeOutcome(media("unreadable")))
        }
        assertEquals(2, resolutions)
    }

    @Test
    fun failedTrackRetentionUsesTheSameBoundAsSuccessfulResults() = runTest {
        var resolutions = 0
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ -> error("No URL should reach decoding") },
            AnalysisUrlResolver { resolutions++; null }, UnavailableBeatModelLoader("test"),
            StandardTestDispatcher(testScheduler), cacheSize = 2,
        )
        listOf("one", "two", "three", "one").forEach { analyzer.analyze(media(it)) }
        assertEquals(4, resolutions)
    }
}
