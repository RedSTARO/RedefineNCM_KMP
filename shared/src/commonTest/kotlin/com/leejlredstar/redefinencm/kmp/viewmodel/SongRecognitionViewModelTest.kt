package com.leejlredstar.redefinencm.kmp.viewmodel

import com.leejlredstar.redefinencm.kmp.data.api.dto.AudioMatch
import com.leejlredstar.redefinencm.kmp.data.api.dto.AudioMatchData
import com.leejlredstar.redefinencm.kmp.data.api.dto.AudioMatchResult
import com.leejlredstar.redefinencm.kmp.data.api.dto.AudioMatchSong
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongAlbum
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongArtist
import com.leejlredstar.redefinencm.kmp.player.InMemoryPlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.recognition.CapturedPcm
import com.leejlredstar.redefinencm.kmp.recognition.MicrophoneRecorder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class SongRecognitionViewModelTest {
    @Test
    fun recognitionResumesTheSelectionActuallyPausedAtAnAudibleHandover() = runTest {
        val base = InMemoryPlatformPlayer(scope = backgroundScope)
        base.setQueue(listOf(MediaInfo("old", "Old", "Test"), MediaInfo("next", "Next", "Test")))
        base.play()
        val player = object : PlatformPlayer by base {
            override fun pause() {
                // The native output clock crossed a hand-over since the last UI snapshot.
                base.skipToIndex(1)
                base.pause()
            }
        }
        val viewModel = createViewModel(player, { _, _ -> matchedResponse(101L) })
        viewModel.beginPermissionRequest()
        viewModel.onPermissionResult(true)
        runCurrent()
        assertFalse(base.isPlaying.value)
        viewModel.cancelRecognition()
        assertEquals("next", base.currentMedia.value?.id)
        assertTrue(base.isPlaying.value)
        base.release()
    }

    @Test
    fun closingRecognitionDoesNotStartANewSelectionEvenWithTheSameMediaId() = runTest {
        for (nextId in listOf("different", "original")) {
            val player = InMemoryPlatformPlayer(scope = backgroundScope)
            val modelScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val viewModel = createViewModel(player, { _, _ -> matchedResponse(101L) }, modelScope)
            try {
                player.setQueue(listOf(MediaInfo("original", "Original", "Test")))
                player.play()
                viewModel.beginPermissionRequest()
                viewModel.onPermissionResult(true)
                runCurrent()
                assertFalse(player.isPlaying.value)
                // Another control selected an item while the recognition page was open.
                // Re-selecting the same ID is a new occurrence too.
                player.setQueue(listOf(MediaInfo(nextId, "Selected elsewhere", "Test")))
                player.pause()
                viewModel.close()
                assertFalse(player.isPlaying.value)
                assertEquals(nextId, player.currentMedia.value?.id)
            } finally {
                viewModel.close()
                player.release()
            }
        }
    }

    @Test
    fun cancellingRecognitionOnlyResumesTheUnchangedSelectionItPaused() = runTest {
        for (initiallyPlaying in listOf(false, true)) {
            val player = InMemoryPlatformPlayer(scope = backgroundScope)
            val viewModel = createViewModel(player, { _, _ -> matchedResponse(101L) })
            player.setQueue(listOf(MediaInfo("original", "Original", "Test")))
            if (initiallyPlaying) player.play()
            viewModel.beginPermissionRequest()
            viewModel.onPermissionResult(true)
            runCurrent()
            viewModel.cancelRecognition()
            assertEquals(initiallyPlaying, player.isPlaying.value)
            // The resume is consumed once; a later pause stays paused.
            player.pause()
            viewModel.cancelRecognition()
            assertFalse(player.isPlaying.value)
            player.release()
        }
    }

    @Test
    fun successfulRecognitionPausesPlaybackAndPublishesPlayableResults() = runTest {
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        player.setQueue(listOf(MediaInfo(id = "old", title = "Old", artist = "Artist")))
        player.play()
        val matchRequests = mutableListOf<Pair<Int, String>>()
        val viewModel = createViewModel(
            player = player,
            matchAudio = { durationSeconds, fingerprint ->
                matchRequests += durationSeconds to fingerprint
                matchedResponse(101L, 202L)
            },
        )

        viewModel.beginPermissionRequest()
        assertIs<SongRecognitionUiState.RequestingPermission>(viewModel.uiState.value)
        viewModel.onPermissionResult(granted = true)
        advanceUntilIdle()

        assertFalse(player.isPlaying.value)
        assertEquals(listOf(3 to "test-fingerprint"), matchRequests)
        val results = assertIs<SongRecognitionUiState.Results>(viewModel.uiState.value)
        assertEquals(listOf(101L, 202L), results.matches.map { it.song.id })

        viewModel.play(results.matches.first())
        assertEquals(listOf("101"), player.queueSnapshot.value.items.map { it.id })
        assertTrue(player.isPlaying.value)

        viewModel.addToQueue(results.matches.last())
        assertEquals(listOf("101", "202"), player.queueSnapshot.value.items.map { it.id })
        player.release()
    }

    @Test
    fun cancelledRecognitionIgnoresLateNetworkResult() = runTest {
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        val matchStarted = CompletableDeferred<Unit>()
        val releaseMatch = CompletableDeferred<AudioMatch?>()
        val viewModel = createViewModel(
            player = player,
            matchAudio = { _, _ ->
                matchStarted.complete(Unit)
                withContext(NonCancellable) { releaseMatch.await() }
            },
        )

        viewModel.beginPermissionRequest()
        viewModel.onPermissionResult(granted = true)
        runCurrent()
        matchStarted.await()

        viewModel.cancelRecognition()
        assertIs<SongRecognitionUiState.Idle>(viewModel.uiState.value)
        releaseMatch.complete(matchedResponse(999L))
        advanceUntilIdle()

        assertIs<SongRecognitionUiState.Idle>(viewModel.uiState.value)
        assertTrue(player.queueSnapshot.value.items.isEmpty())
        player.release()
    }

    @Test
    fun losingTopResumedOwnershipReleasesCaptureWithoutRestartingOrPausingPlayback() = runTest {
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        player.setQueue(listOf(MediaInfo("song", "Song", "Artist")))
        player.play()
        var captures = 0
        var releases = 0
        val recorder = object : MicrophoneRecorder {
            override suspend fun capture(durationMillis: Long, onProgress: (Long, Float) -> Unit): CapturedPcm {
                captures++
                try {
                    awaitCancellation()
                } finally {
                    releases++
                }
            }
        }
        val model = SongRecognitionViewModel(
            recorder = recorder,
            player = player,
            matchAudio = { _, _ -> error("An interrupted capture cannot be matched") },
            prepareSamples = { captured, _ -> captured.monoSamples },
            generateFingerprint = { "test-fingerprint" },
            processingDispatcher = StandardTestDispatcher(testScheduler),
            scope = backgroundScope,
        )
        model.beginPermissionRequest()
        model.setMicrophoneWindowActive(false) // Permission dialog takes foreground ownership.
        model.onPermissionResult(granted = true)
        runCurrent()
        assertEquals(0, captures)
        model.setMicrophoneWindowActive(true)
        runCurrent()
        assertEquals(1, captures)
        assertFalse(player.isPlaying.value)

        model.setMicrophoneWindowActive(false) // The other activity has focus in split screen.
        runCurrent()
        assertEquals(1, releases)
        assertTrue(player.isPlaying.value)
        assertFalse(model.beginPermissionRequest())
        assertTrue(assertIs<SongRecognitionUiState.MicrophoneUnavailable>(model.uiState.value).canRetry)

        model.setMicrophoneWindowActive(true)
        runCurrent()
        assertEquals(1, captures)
        assertTrue(model.beginPermissionRequest())
        model.onPermissionResult(granted = true)
        runCurrent()
        assertEquals(2, captures)
        model.close()
        player.release()
    }

    @Test
    fun cancellingWaitsForRecorderCleanupBeforeResumingPlayback() = runTest {
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        player.setQueue(listOf(MediaInfo("song", "Song", "Artist")))
        player.play()
        val mayRelease = CompletableDeferred<Unit>()
        val released = CompletableDeferred<Unit>()
        val model = SongRecognitionViewModel(
            recorder = object : MicrophoneRecorder {
                override suspend fun capture(durationMillis: Long, onProgress: (Long, Float) -> Unit): CapturedPcm {
                    try {
                        awaitCancellation()
                    } finally {
                        withContext(NonCancellable) { mayRelease.await(); released.complete(Unit) }
                    }
                }
            },
            player = player,
            matchAudio = { _, _ -> error("A cancelled capture should not be matched") },
            prepareSamples = { captured, _ -> captured.monoSamples },
            generateFingerprint = { "test-fingerprint" },
            processingDispatcher = StandardTestDispatcher(testScheduler),
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        )
        try {
            model.beginPermissionRequest()
            model.onPermissionResult(true)
            runCurrent()
            assertIs<SongRecognitionUiState.Listening>(model.uiState.value)
            model.cancelRecognition()
            runCurrent()
            assertFalse(released.isCompleted)
            assertFalse(player.isPlaying.value)
            mayRelease.complete(Unit)
            runCurrent()
            assertTrue(released.isCompleted)
            assertTrue(player.isPlaying.value)
        } finally {
            mayRelease.complete(Unit)
            model.close()
            player.release()
        }
    }

    @Test
    fun aMatchFinishingAfterFocusLossCannotStartAnotherCapture() = runTest {
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        player.setQueue(listOf(MediaInfo("song", "Song", "Artist")))
        player.play()
        val releaseMatch = CompletableDeferred<Unit>()
        var matchCalls = 0
        val model = createViewModel(
            player = player,
            matchAudio = { _, _ ->
                matchCalls++
                releaseMatch.await()
                AudioMatch(code = 200, data = AudioMatchData(type = 0))
            },
            modelScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        )
        model.beginPermissionRequest()
        model.onPermissionResult(granted = true)
        runCurrent()
        assertIs<SongRecognitionUiState.Recognizing>(model.uiState.value)
        model.setMicrophoneWindowActive(false)
        releaseMatch.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, matchCalls)
        assertTrue(player.isPlaying.value)
        assertTrue(assertIs<SongRecognitionUiState.MicrophoneUnavailable>(model.uiState.value).canRetry)
        model.close()
        player.release()
    }

    @Test
    fun responseClassificationKeepsNoMatchAndMissingDataSeparate() {
        val noMatch = classifyAudioMatch(
            AudioMatch(
                code = 200,
                data = AudioMatchData(type = 0, noMatchReason = 10),
            ),
        )
        val protocolFailure = classifyAudioMatch(AudioMatch(code = 200, data = null))

        assertEquals(10, assertIs<AudioMatchOutcome.NoMatch>(noMatch).reason)
        assertIs<AudioMatchOutcome.Error>(protocolFailure)
    }

    private fun TestScope.createViewModel(
        player: PlatformPlayer,
        matchAudio: suspend (Int, String) -> AudioMatch?,
        modelScope: CoroutineScope = this,
    ): SongRecognitionViewModel = SongRecognitionViewModel(
        recorder = object : MicrophoneRecorder {
            override suspend fun capture(
                durationMillis: Long,
                onProgress: (elapsedMillis: Long, level: Float) -> Unit,
            ): CapturedPcm {
                onProgress(durationMillis / 2L, 0.5f)
                return CapturedPcm(FloatArray(24_000), 8_000)
            }
        },
        player = player,
        matchAudio = matchAudio,
        prepareSamples = { captured, _ -> captured.monoSamples },
        generateFingerprint = { "test-fingerprint" },
        processingDispatcher = StandardTestDispatcher(testScheduler),
        scope = modelScope,
    )

    private fun matchedResponse(vararg ids: Long): AudioMatch = AudioMatch(
        code = 200,
        data = AudioMatchData(
            type = 1,
            queryId = "query-id",
            result = ids.mapIndexed { index, id ->
                AudioMatchResult(
                    startTime = index * 1_000L,
                    song = AudioMatchSong(
                        id = id,
                        name = "Song $id",
                        artists = listOf(SongArtist(id = id, name = "Artist $id")),
                        album = SongAlbum(
                            id = id,
                            name = "Album $id",
                            picUrl = "https://example.test/$id.jpg",
                        ),
                        duration = 180_000L,
                    ),
                )
            },
            noMatchReason = 0,
        ),
    )
}
