package com.leejlredstar.redefinencm.kmp.viewmodel

import com.leejlredstar.redefinencm.kmp.data.Repository
import com.leejlredstar.redefinencm.kmp.data.api.dto.AudioMatch
import com.leejlredstar.redefinencm.kmp.data.api.dto.AudioMatchSong
import com.leejlredstar.redefinencm.kmp.data.api.dto.SongDetailSongs
import com.leejlredstar.redefinencm.kmp.data.toPlayerMediaInfo
import com.leejlredstar.redefinencm.kmp.i18n.UiText
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.recognition.AudioFingerprint
import com.leejlredstar.redefinencm.kmp.recognition.CapturedPcm
import com.leejlredstar.redefinencm.kmp.recognition.InsecureMicrophoneContextException
import com.leejlredstar.redefinencm.kmp.recognition.MicrophoneBusyException
import com.leejlredstar.redefinencm.kmp.recognition.MicrophonePermissionDeniedException
import com.leejlredstar.redefinencm.kmp.recognition.MicrophoneRecorder
import com.leejlredstar.redefinencm.kmp.recognition.MicrophoneUnavailableException
import com.leejlredstar.redefinencm.kmp.recognition.prepareRecognitionSamples
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.leejlredstar.redefinencm.kmp.player.PlaybackSource

data class RecognizedSongMatch(
    val startTimeMs: Long,
    val song: SongDetailSongs,
)

sealed interface SongRecognitionUiState {
    data object Idle : SongRecognitionUiState
    data object RequestingPermission : SongRecognitionUiState
    data class Listening(
        val elapsedMillis: Long,
        val level: Float,
        /** 1 for the first three seconds; later numbers are the automatic retries. */
        val attempt: Int = 1,
    ) : SongRecognitionUiState
    data object Recognizing : SongRecognitionUiState
    data class Results(val matches: List<RecognizedSongMatch>) : SongRecognitionUiState
    data class NoMatch(val reason: Int?) : SongRecognitionUiState
    data object PermissionDenied : SongRecognitionUiState
    data class MicrophoneUnavailable(
        val message: String,
        val canRetry: Boolean,
    ) : SongRecognitionUiState
    data class Error(val message: String) : SongRecognitionUiState
}

internal sealed interface AudioMatchOutcome {
    data class Results(val matches: List<RecognizedSongMatch>) : AudioMatchOutcome
    data class NoMatch(val reason: Int?) : AudioMatchOutcome
    data class Error(val message: String) : AudioMatchOutcome
}

internal fun classifyAudioMatch(response: AudioMatch?): AudioMatchOutcome {
    if (response == null) {
        return AudioMatchOutcome.Error(strings.recognitionRequestFailed)
    }
    val data = response.data
        ?: return AudioMatchOutcome.Error(strings.recognitionNoValidData)
    if (data.type == 0) {
        return AudioMatchOutcome.NoMatch(data.noMatchReason)
    }
    if (data.type != 1) {
        return AudioMatchOutcome.Error(strings.recognitionUnknownStatus(data.type))
    }

    val seenSongIds = mutableSetOf<Long>()
    val matches = buildList {
        data.result.orEmpty().forEach { result ->
            if (result.song.id != 0L && seenSongIds.add(result.song.id)) {
                add(
                    RecognizedSongMatch(
                        startTimeMs = result.startTime,
                        song = result.song.toSongDetailSongs(),
                    ),
                )
            }
        }
    }
    return if (matches.isEmpty()) {
        AudioMatchOutcome.Error(strings.recognitionNoMatches)
    } else {
        AudioMatchOutcome.Results(matches)
    }
}

internal fun AudioMatchSong.toSongDetailSongs(): SongDetailSongs = SongDetailSongs(
    id = id,
    name = name,
    ar = artists,
    al = album,
    dt = duration,
    mv = mvid,
)

class SongRecognitionViewModel internal constructor(
    private val recorder: MicrophoneRecorder,
    private val player: PlatformPlayer,
    private val matchAudio: suspend (durationSeconds: Int, fingerprint: String) -> AudioMatch?,
    private val prepareSamples: suspend (CapturedPcm, durationMillis: Long) -> FloatArray,
    private val generateFingerprint: suspend (FloatArray) -> String,
    private val processingDispatcher: CoroutineDispatcher,
    private val scope: CoroutineScope,
) {
    constructor(
        repository: Repository,
        recorder: MicrophoneRecorder,
        player: PlatformPlayer,
    ) : this(
        recorder = recorder,
        player = player,
        matchAudio = repository::audioMatch,
        prepareSamples = { pcm, duration ->
            val context = currentCoroutineContext()
            prepareRecognitionSamples(pcm, duration) { context.ensureActive() }
        },
        generateFingerprint = { samples ->
            val context = currentCoroutineContext()
            AudioFingerprint.generate(samples) { context.ensureActive() }
        },
        processingDispatcher = Dispatchers.Default,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
    )

    private val _uiState = MutableStateFlow<SongRecognitionUiState>(SongRecognitionUiState.Idle)
    val uiState: StateFlow<SongRecognitionUiState> = _uiState.asStateFlow()

    private val recognitionGeneration = MutableStateFlow(0L)
    private var recognitionJob: Job? = null
    private var captureFinished: CompletableDeferred<Unit>? = null
    private var closed = false
    private var microphoneWindowActive = true
    private var permissionGrantedWhileInactive = false
    // Playback this screen paused to hear the room. It is given back when the user leaves or
    // cancels without choosing a result.
    private data class PausedSelection(val mediaId: String, val occurrence: Long)
    private var pausedForRecognition: PausedSelection? = null

    fun beginPermissionRequest(): Boolean {
        if (closed || !microphoneWindowActive) return false
        invalidateActiveRecognition()
        _uiState.value = SongRecognitionUiState.RequestingPermission
        return true
    }

    fun onPermissionResult(granted: Boolean) {
        if (closed || _uiState.value !is SongRecognitionUiState.RequestingPermission) return
        if (!granted) {
            _uiState.value = SongRecognitionUiState.PermissionDenied
        } else if (microphoneWindowActive) {
            startRecognition()
        } else {
            // The system permission dialog can briefly own the top-resumed position. Do not open
            // the recorder until the result AND foreground ownership have both returned.
            permissionGrantedWhileInactive = true
        }
    }

    fun setMicrophoneWindowActive(active: Boolean) {
        if (closed) return
        microphoneWindowActive = active
        if (active) {
            if (permissionGrantedWhileInactive && _uiState.value is SongRecognitionUiState.RequestingPermission) {
                permissionGrantedWhileInactive = false
                startRecognition()
            }
        } else if (_uiState.value is SongRecognitionUiState.Listening) {
            // Processing a completed capture doesn't need the microphone. Interrupt only live
            // capture, and never start recording again without the user's retry.
            invalidateActiveRecognition()
            reportMicrophoneWindowLost()
        }
    }

    private fun reportMicrophoneWindowLost() {
        _uiState.value = SongRecognitionUiState.MicrophoneUnavailable(
            message = strings.recognitionMicrophoneWindowLost,
            canRetry = true,
        )
        resumeAfterRecorderStops()
    }

    fun cancelRecognition() {
        if (closed) return
        invalidateActiveRecognition()
        _uiState.value = SongRecognitionUiState.Idle
        resumeAfterRecorderStops()
    }

    fun play(match: RecognizedSongMatch) {
        if (closed) return
        pausedForRecognition = null
        PlaybackSource.set(UiText { it.songRecognition })
        player.setQueue(listOf(match.song.toPlayerMediaInfo()), 0)
        player.play()
    }

    fun addToQueue(match: RecognizedSongMatch) {
        if (closed) return
        player.addToQueue(match.song.toPlayerMediaInfo())
    }

    fun close() {
        if (closed) return
        closed = true
        invalidateActiveRecognition()
        resumeAfterRecorderStops(closeScope = true)
    }

    private fun resumeAfterRecorderStops(closeScope: Boolean = false) {
        val cleanup = captureFinished
        val generation = recognitionGeneration.value
        if (cleanup == null) {
            resumePausedPlayback()
            if (closeScope) scope.cancel()
        } else {
            scope.launch {
                cleanup.join()
                if (generation == recognitionGeneration.value) resumePausedPlayback()
                if (closeScope) scope.cancel()
            }
        }
    }

    private fun resumePausedPlayback() {
        val paused = pausedForRecognition ?: return
        pausedForRecognition = null
        // System media controls and the rest of the app can select another occurrence while
        // this page is open. Its pause/resume belongs only to the selection it interrupted.
        if (player.currentMedia.value?.id == paused.mediaId &&
            player.playbackOccurrence.value == paused.occurrence && !player.isPlaying.value
        ) player.play()
    }

    private fun startRecognition() {
        val wasPlaying = player.isPlaying.value
        player.pause()
        if (wasPlaying) {
            // Pause may first catch the queue up with an audible transition. Remember the
            // occurrence actually paused, rather than the previous polling snapshot.
            pausedForRecognition = player.currentMedia.value?.id?.let {
                PausedSelection(it, player.playbackOccurrence.value)
            }
        }
        recognitionJob?.cancel()
        val generation = recognitionGeneration.updateAndGet { it + 1L }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                // Three seconds is one fingerprint. A miss usually means the sample caught a quiet
                // or noisy moment, so it listens again on its own a couple of times before
                // reporting no match.
                captureFinished?.join()
                var attempt = 1
                var outcome: AudioMatchOutcome
                while (true) {
                    // Ownership can change before this coroutine starts or while a match for
                    // the previous capture is in flight. Never reacquire input in that case.
                    if (!microphoneWindowActive) {
                        reportMicrophoneWindowLost()
                        return@launch
                    }
                    _uiState.value = SongRecognitionUiState.Listening(0L, 0f, attempt)
                    val currentAttempt = attempt
                    val cleanup = CompletableDeferred<Unit>()
                    captureFinished = cleanup
                    val captured = try {
                        recorder.capture(
                            durationMillis = AudioFingerprint.DURATION_MILLIS,
                            onProgress = { elapsedMillis, level ->
                                // Android reports progress from its IO thread. Do not let an in-flight
                                // tick replace the interrupted state already published on the UI thread.
                                _uiState.update { current ->
                                    if (recognitionGeneration.value == generation &&
                                        current is SongRecognitionUiState.Listening && current.attempt == currentAttempt
                                    ) {
                                        current.copy(
                                            elapsedMillis = elapsedMillis.coerceIn(0L, AudioFingerprint.DURATION_MILLIS),
                                            level = level.coerceIn(0f, 1f),
                                        )
                                    } else {
                                        current
                                    }
                                }
                            },
                        )
                    } finally {
                        captureFinished = null
                        cleanup.complete(Unit)
                    }
                    if (recognitionGeneration.value != generation) return@launch
                    _uiState.value = SongRecognitionUiState.Recognizing

                    val fingerprint = withContext(processingDispatcher) {
                        val samples = prepareSamples(captured, AudioFingerprint.DURATION_MILLIS)
                        generateFingerprint(samples)
                    }
                    if (recognitionGeneration.value != generation) return@launch

                    outcome = classifyAudioMatch(
                        matchAudio(
                            (AudioFingerprint.DURATION_MILLIS / 1_000L).toInt(),
                            fingerprint,
                        ),
                    )
                    if (recognitionGeneration.value != generation) return@launch
                    if (outcome !is AudioMatchOutcome.NoMatch || attempt >= MaxRecognitionAttempts) break
                    attempt += 1
                }
                _uiState.value = when (outcome) {
                    is AudioMatchOutcome.Results -> SongRecognitionUiState.Results(outcome.matches)
                    is AudioMatchOutcome.NoMatch -> SongRecognitionUiState.NoMatch(outcome.reason)
                    is AudioMatchOutcome.Error -> SongRecognitionUiState.Error(outcome.message)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: MicrophonePermissionDeniedException) {
                if (recognitionGeneration.value == generation) {
                    _uiState.value = SongRecognitionUiState.PermissionDenied
                }
            } catch (failure: MicrophoneBusyException) {
                if (recognitionGeneration.value == generation) {
                    _uiState.value = SongRecognitionUiState.MicrophoneUnavailable(
                        message = failure.message ?: strings.microphoneBusy,
                        canRetry = true,
                    )
                }
            } catch (failure: InsecureMicrophoneContextException) {
                if (recognitionGeneration.value == generation) {
                    _uiState.value = SongRecognitionUiState.MicrophoneUnavailable(
                        message = failure.message ?: strings.recognitionMicUnavailable,
                        canRetry = false,
                    )
                }
            } catch (failure: MicrophoneUnavailableException) {
                if (recognitionGeneration.value == generation) {
                    _uiState.value = SongRecognitionUiState.MicrophoneUnavailable(
                        message = failure.message ?: strings.microphoneUnavailable,
                        canRetry = true,
                    )
                }
            } catch (failure: Exception) {
                if (recognitionGeneration.value == generation) {
                    _uiState.value = SongRecognitionUiState.Error(
                        failure.message ?: strings.recognitionFailed,
                    )
                }
            } finally {
                if (
                    recognitionGeneration.value == generation &&
                    currentCoroutineContext()[Job] == recognitionJob
                ) {
                    recognitionJob = null
                }
            }
        }
        recognitionJob = job
        job.start()
    }

    private fun invalidateActiveRecognition() {
        permissionGrantedWhileInactive = false
        recognitionGeneration.updateAndGet { it + 1L }
        recognitionJob?.cancel()
        recognitionJob = null
    }
}

/** One try plus two automatic retries: nine seconds of listening at most. */
internal const val MaxRecognitionAttempts = 3
