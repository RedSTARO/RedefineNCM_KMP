package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SmartPlaylistServiceTest {
    private fun track(i: Int, duration: Long = 180_000) = MediaInfo("$i", "Track $i", "Test", duration = duration)

    @Test
    fun analysisBudgetDoesNotDropQueueEntriesOrLoadAModel() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val decoded = mutableListOf<String>()
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { url, _, _ ->
                decoded += url
                DecodedTrackEnds(180_000, null, null)
            },
            AnalysisUrlResolver { it.id },
            BeatModelLoader { error("A preview must not download the model") },
            dispatcher,
        )
        val progress = mutableListOf<SmartPlaylistProgress>()
        val input = listOf(track(100, 5_000)) + (0..30).map { track(it) } + track(0)
        val service = SmartPlaylistService(analyzer, compute = dispatcher)
        val result = service.prepare(input, progress::add)
        val limit = SmartPlaylistService.MAX_NEW_ANALYSES
        assertEquals((0 until limit).map(Int::toString), decoded)
        assertEquals((0..limit).map { SmartPlaylistProgress(it, limit) }, progress)
        assertEquals(input, result.tracks)
        assertEquals(0, result.analyzedCount)
        assertEquals(0, result.order.confirmedPairs)
        assertEquals(BeatAcceleratorState.NotLoaded, analyzer.accelerator.value)
    }

    @Test
    fun cancellationStopsTheUnsharedDecodeAndNeverStartsCatalogLookup() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val entered = CompletableDeferred<Unit>()
        val exited = CompletableDeferred<Unit>()
        var catalogCalled = false
        var prepared = false
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ ->
                entered.complete(Unit)
                try { awaitCancellation() } finally { exited.complete(Unit) }
            },
            AnalysisUrlResolver { it.id },
            UnavailableBeatModelLoader("test"),
            dispatcher,
        )
        val service = SmartPlaylistService(analyzer, PlaylistHintLookup { catalogCalled = true; emptyMap() }, dispatcher)
        val job = launch {
            service.prepare(listOf(track(1), track(2)))
            prepared = true
        }
        entered.await()
        job.cancelAndJoin()
        exited.await()
        assertTrue(job.isCancelled)
        assertFalse(catalogCalled)
        assertFalse(prepared)
    }
}
