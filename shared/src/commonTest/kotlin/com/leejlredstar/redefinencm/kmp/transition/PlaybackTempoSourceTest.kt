package com.leejlredstar.redefinencm.kmp.transition

import com.leejlredstar.redefinencm.kmp.player.InMemoryPlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.util.DownloadedSongSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TestTimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackTempoSourceTest {
    private fun analyzer() = TrackAnalyzer(
        TrackEndsDecoder { _, _, _ -> error("the visualizer must not decode the full track") },
        AnalysisUrlResolver { error("the visualizer must not resolve an audio stream") },
        BeatModelLoader { error("the visualizer must not load a beat model") },
    )

    @Test
    fun missingLocalTempoTriesTheCatalogOnceAndNeverLooksUpAnotherProvider() = runTest {
        val localDecodes = mutableListOf<String>()
        val requests = mutableListOf<Long>()
        val source = PlaybackTempoSource(
            analyzer = analyzer(),
            localAudio = AnalysisLocalAudio { id -> "content://fixture/$id" },
            localDecoder = LocalTrackIntroDecoder { uri, length ->
                localDecodes += uri
                assertEquals(24_000L, length)
                AnalysisWindow(0L, FloatArray(3_000)) // Silent intro is not a beat.
            },
            catalogBpm = { id -> requests.add(id); if (id == 123L) 72.0 else Double.NaN },
            compute = StandardTestDispatcher(testScheduler),
        )
        suspend fun bpm(id: String) = source.observeBpm(id, flowOf(0L)).first()
        assertEquals(72.0, bpm("123"))
        assertEquals(72.0, bpm("ncm:123"))
        repeat(2) { assertNull(bpm("777")) }
        for (id in listOf("qq:123", "fixture:404", "0")) assertNull(bpm(id))
        assertEquals(listOf(123L, 777L), requests)
        assertEquals(listOf("content://fixture/123", "content://fixture/777"), localDecodes)
    }

    @Test
    fun leavingCancelsTheLookupWithoutCachingItsCancellation() = runTest {
        var requests = 0
        val source = PlaybackTempoSource(analyzer(), null, null, catalogBpm = {
            if (++requests == 1) awaitCancellation() else 150.0
        }, compute = StandardTestDispatcher(testScheduler))
        val job = launch { source.observeBpm("123", flowOf(0L)).first() }
        runCurrent()
        assertEquals(1, requests)
        job.cancelAndJoin()
        assertEquals(150.0, source.observeBpm("123", flowOf(0L)).first())
        assertEquals(2, requests)
    }

    @Test
    fun slowLookupDoesNotBlockTheNextSongOrOverwriteTheSameIdOnReturn() = runTest {
        val player = InMemoryPlatformPlayer(backgroundScope)
        val tracks = listOf(MediaInfo("123", "A", "fixture"), MediaInfo("456", "B", "fixture"))
        player.setQueue(tracks)
        val firstOccurrence = player.playbackOccurrence.value
        val oldAnswer = CompletableDeferred<Double>()
        var aRequests = 0
        val source = PlaybackTempoSource(analyzer(), null, null, catalogBpm = { id ->
            if (id == 456L) 150.0
            else if (++aRequests == 1) withContext(NonCancellable) { oldAnswer.await() }
            else 96.0
        }, compute = StandardTestDispatcher(testScheduler))
        val oldUpdates = mutableListOf<Double?>()
        val old = backgroundScope.launch {
            source.observeSelectionBpm(player, "123", firstOccurrence).collect { oldUpdates += it }
        }
        try {
            runCurrent()
            assertEquals(0, aRequests, "Restored/paused playback must not start a lookup")
            player.play()
            runCurrent()
            assertEquals(1, aRequests)

            player.skipToIndex(1)
            val b = player.playbackOccurrence.value
            val next = backgroundScope.launch {
                assertEquals(150.0, source.observeSelectionBpm(player, "456", b).first())
            }
            runCurrent()
            assertTrue(next.isCompleted, "The next song must not wait on the old transport")

            player.skipToIndex(0)
            val returned = player.playbackOccurrence.value
            assertEquals(96.0, source.observeSelectionBpm(player, "123", returned).first())
            oldAnswer.complete(72.0)
            runCurrent()
            assertTrue(oldUpdates.all { it == null }, "The first A published after it was replaced: $oldUpdates")
            assertEquals(96.0, source.observeSelectionBpm(player, "123", returned).first())
            assertEquals(2, aRequests)
        } finally {
            oldAnswer.complete(72.0)
            old.cancelAndJoin()
            player.release()
        }
    }

    @Test
    fun repeatedEqualQueueItemCancelsItsPreviousLookup() = runTest {
        val player = InMemoryPlatformPlayer(backgroundScope)
        val track = MediaInfo("123", "A", "fixture")
        player.setQueue(listOf(track, track))
        player.play()
        val initial = player.playbackOccurrence.value
        val cancelled = CompletableDeferred<Unit>()
        var requests = 0
        val source = PlaybackTempoSource(analyzer(), null, null, catalogBpm = {
            if (++requests == 1) {
                try {
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            } else 150.0
        }, compute = StandardTestDispatcher(testScheduler))
        val oldUpdates = mutableListOf<Double?>()
        val old = backgroundScope.launch {
            source.observeSelectionBpm(player, track.id, initial).collect { oldUpdates += it }
        }
        try {
            runCurrent()
            player.skipToIndex(1)
            runCurrent()
            assertEquals(track, player.currentMedia.value)
            assertTrue(cancelled.isCompleted)
            assertEquals(listOf<Double?>(null), oldUpdates)
            assertEquals(150.0, source.observeSelectionBpm(player, track.id, player.playbackOccurrence.value).first())
        } finally {
            old.cancelAndJoin()
            player.release()
        }
    }

    @Test
    fun catalogMissIsRetriedOnReentryOnlyAfterTheRetryInterval() = runTest {
        val clock = TestTimeSource()
        var requests = 0
        val source = PlaybackTempoSource(analyzer(), null, null, catalogBpm = {
            if (++requests == 1) error("offline") else 150.0
        }, compute = StandardTestDispatcher(testScheduler), clock = clock)
        suspend fun bpm() = source.observeBpm("123", flowOf(0L)).first()
        assertNull(bpm())
        clock += 29.seconds
        assertNull(bpm())
        assertEquals(1, requests)
        clock += 1.seconds
        assertEquals(150.0, bpm())
        assertEquals(2, requests)
    }

    @Test
    fun publishedDownloadReplacesACatalogHintAndChangingItsFileInvalidatesLocalTempo() = runTest {
        val download = MutableStateFlow<DownloadedSongSnapshot?>(null)
        val uri = "file:/fixture/123.wav"
        val seen = mutableListOf<Double?>()
        var catalogReads = 0
        var localReads = 0
        val slow = pcmGroove(72.0)
        val fast = pcmGroove(150.0)
        val source = PlaybackTempoSource(
            analyzer(), null,
            LocalTrackIntroDecoder { path, length ->
                assertEquals(uri, path)
                assertEquals(24_000L, length)
                AnalysisWindow(0L, if (++localReads == 1) slow else fast)
            },
            catalogBpm = { catalogReads++; 120.0 },
            compute = StandardTestDispatcher(testScheduler),
            downloadedTrack = { id -> assertEquals(123L, id); download },
        )
        backgroundScope.launch { source.observeBpm("123", flowOf(0L)).collect { seen += it } }
        runCurrent()
        assertEquals(listOf<Double?>(120.0), seen)
        val firstFile = DownloadedSongSnapshot(123L, "123.wav", uri, 1_058_444L, 1_000L)
        download.value = firstFile
        runCurrent()
        assertEquals(72.0, assertNotNull(seen.last()), 0.5)
        download.value = firstFile.copy(lastModifiedEpochMillis = 2_000L)
        runCurrent()
        assertEquals(150.0, assertNotNull(seen.last()), 0.5)
        download.value = null
        runCurrent()
        assertEquals(120.0, seen.last())
        assertEquals(2, localReads)
        download.value = firstFile // The replacement may report the original URI, size and timestamp.
        runCurrent()
        assertEquals(150.0, assertNotNull(seen.last()), 0.5)
        assertEquals(3, localReads)
        assertEquals(1, catalogReads)
    }

    @Test
    fun localIntroMeasuresTheBeatButNotTheQuietBedOnItsOwn() {
        for (bpm in listOf(72.0, 150.0)) {
            assertEquals(bpm, assertNotNull(estimateLocalIntroBpm(AnalysisWindow(0L, pcmGroove(bpm)))), 0.5)
        }
        assertNull(estimateLocalIntroBpm(AnalysisWindow(0L, pcmGroove(null))))
    }

    @Test
    fun cachedAnalysisIsObservableWithoutStartingWorkForTheObserver() = runTest {
        var reads = 0
        val analyzer = TrackAnalyzer(
            TrackEndsDecoder { _, _, _ -> reads++; DecodedTrackEnds(80_000L, null, null) },
            AnalysisUrlResolver { "file:/local" }, UnavailableBeatModelLoader("test"),
            StandardTestDispatcher(testScheduler),
        )
        val updates = mutableListOf<TrackAnalysis?>()
        backgroundScope.launch { analyzer.observeCached("123").collect { updates += it } }
        runCurrent()
        assertEquals(listOf<TrackAnalysis?>(null), updates)
        assertEquals(0, reads)
        val measured = assertNotNull(analyzer.analyze(MediaInfo("123", "fixture", "fixture")))
        runCurrent()
        assertEquals(listOf(null, measured), updates)
        assertEquals(1, reads)
    }

    @Test
    fun selectsTheEndingBpmOnlyNearTheEndOfAnOverlappingWindow() {
        fun section(bpm: Double, confidence: Double = 0.9) = SectionAnalysis(
            0L, 80_000L, EnergyProfile(0L, emptyList()),
            BeatGrid(0.0, 60_000.0 / bpm, 4, 0, confidence, 0.8), null,
        )
        val analysis = TrackAnalysis("123", 80_000L, section(72.0), section(150.0), null)
        val tempo = assertNotNull(analysis.measuredTempo())
        assertEquals(72.0, tempo.at(0L), 0.001)
        assertEquals(72.0, tempo.at(49_999L), 0.001)
        assertEquals(150.0, tempo.at(50_000L), 0.001)
        assertEquals(72.0, assertNotNull(analysis.copy(tail = section(150.0, 0.3)).measuredTempo()).at(79_000L), 0.001)
        assertNull(analysis.copy(head = section(72.0, 0.3), tail = null).measuredTempo())
    }

    @Test
    fun catalogFailureIsQuietButCancellationIsNotAnUnavailableBpm() = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        val quiet = PlaybackTempoSource(analyzer(), null, null, { error("offline") }, compute = worker)
        assertNull(quiet.observeBpm("123", flowOf(0L)).first())
        val cancelled = PlaybackTempoSource(analyzer(), null, null, { throw CancellationException() }, compute = worker)
        // This lookup happens inside flatMapLatest's child; no late BPM is emitted.
        val job = backgroundScope.launch { cancelled.observeBpm("123", flowOf(0L)).collect { error("unexpected BPM") } }
        runCurrent()
        job.cancelAndJoin()
    }
}
