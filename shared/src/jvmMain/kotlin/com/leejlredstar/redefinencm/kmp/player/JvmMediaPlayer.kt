package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.data.Repository
import com.leejlredstar.redefinencm.kmp.data.provider.MusicProviderRegistry
import com.leejlredstar.redefinencm.kmp.transition.TransitionCapability
import com.leejlredstar.redefinencm.kmp.transition.TransitionPlan
import com.leejlredstar.redefinencm.kmp.util.DownloadedSongsCache
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import com.leejlredstar.redefinencm.kmp.util.onlinePlaybackQuality
import kotlinx.coroutines.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import javax.sound.sampled.*
import kotlin.math.log10
import kotlin.concurrent.thread

/**
 * Desktop (JVM) [PlatformPlayer]: FFmpeg decodes, [DeckMixer] renders, and a Java Sound
 * [SourceDataLine] plays.
 *
 * Placeholder URIs are resolved by [StreamUrlResolver]: if the song has been downloaded
 * to `~/Music/RedefineNCM/` in a decodable format it uses the scanned local file URI
 * directly; otherwise it fetches a CDN stream URL via [Repository.getSongUrl].
 *
 * Position comes from the line's own count of frames played, mapped back to a track by the
 * mixer's [PlaybackClock]. A wall clock cannot follow a track whose tempo a song transition is
 * stretching, nor the second track that takes over halfway through a blend.
 */
class JvmMediaPlayer(
    private val repo: Repository,
    private val settings: PlatformSettings,
    private val providers: MusicProviderRegistry,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    incomingResolver: StreamUrlResolver? = null,
) : BasePlatformPlayer(settings.persistedPlayerVolume()) {

    // ── URL resolver with offline check ──

    private fun resolverFor(recordFailures: Boolean) = StreamUrlResolver { mediaId ->
        resolveStreamUrl(
            mediaId = mediaId,
            providers = providers,
            localAudioUri = { id ->
                DownloadedSongsCache.ensureInitialized()
                DownloadedSongsCache.snapshot()[id]?.uri?.takeIf(::isJvmPlayableAudioUri)
            },
            onlineUrl = { id, quality -> repo.getSongUrl(id, jvmPlaybackQualityLevel(quality)) },
            quality = { settings.onlinePlaybackQuality() },
            recordFailures = recordFailures,
        )
    }

    private val resolver = resolverFor(recordFailures = true)

    // The next track of a song transition is prepared before anyone is listening to it; its
    // failure must not reach the "this track cannot play" channel.
    private val quietResolver = incomingResolver ?: resolverFor(recordFailures = false)

    // ── Queue state ──

    // Queue mutations, their publication, and the immediate playback decision are serialized.
    // Publication itself happens while JvmQueueState owns its lock, so mutation A can never publish
    // an old snapshot after mutation B has already published a newer one.
    private val queueOperationLock = Any()
    private val queueState = JvmQueueState<MediaInfo>()

    // ── Audio playback state ──

    private val playbackLock = Any()
    private val pauseLock = ReentrantLock()
    private val pauseCondition = pauseLock.newCondition()

    @Volatile private var playbackGeneration = 0L
    @Volatile private var resolveJob: Job? = null
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var line: SourceDataLine? = null
    @Volatile private var mixer: DeckMixer? = null
    @Volatile private var clock: PlaybackClock? = null
    /** The deck already reflected in the queue, scoped to the current playback session. */
    @Volatile private var publishedDeckSequence = 0L
    @Volatile private var pauseRequested = false

    /**
     * When the render loop's current write to the line began (System.nanoTime), or 0 between
     * writes. A healthy line takes a block within its buffer's length; one still blocked after
     * [LOST_LINE_NANOS] lost its device.
     */
    @Volatile private var writeStartedAt = 0L

    /** Where playback resumes when no line is open: after a pause that closed it, or a seek. */
    @Volatile private var seekOffsetMs = 0L
    private val streamReopens = StreamReopenBudget()

    // ── Song transitions ──

    @Volatile private var armedPlan: TransitionPlan? = null
    private data class PreparingTransition(val plan: TransitionPlan, val deckSequence: Long)
    @Volatile private var preparingPlan: PreparingTransition? = null

    private var pollJob: Job? = null

    // ── Internal helpers ──

    /** The item the published duration belongs to; written inside the queue state's lock. */
    private var durationPublishedFor: MediaInfo? = null

    private fun publishQueueLocked(snapshot: PlayQueue<MediaInfo>, selectionChanged: Boolean) {
        val publication = snapshot.asJvmQueuePublication()
        publishQueueSnapshot(
            PlayerQueueSnapshot(
                items = publication.items,
                currentIndex = publication.currentIndex,
                currentMedia = publication.currentMedia,
                shuffleEnabled = publication.shuffleEnabled,
                originalItems = snapshot.items,
                playOrder = snapshot.playOrder,
            ),
        )
        // The decoder's duration belongs to the item it was read from. Edits that keep that item
        // current (adding, moving, shuffling, removing another one) leave it alone: the queue's
        // own value is 0 for an item from the downloads page, which disabled the seek bar.
        val current = publication.currentMedia
        if (selectionChanged || current !== durationPublishedFor) {
            durationPublishedFor = current
            publishDurationFromMedia(current)
        }
    }

    private fun mutateQueue(
        invalidatesPlaybackClaim: Boolean,
        block: (PlayQueue<MediaInfo>) -> PlayQueue<MediaInfo>,
    ): JvmQueueClaim<MediaInfo> = queueState.mutateAndPublish(
        invalidatesPlaybackClaim = invalidatesPlaybackClaim,
        block = block,
        publish = { publishQueueLocked(it, selectionChanged = invalidatesPlaybackClaim) },
    )

    private fun currentQueueClaim(): JvmQueueClaim<MediaInfo> = queueState.current()

    private fun currentQueueModel(): PlayQueue<MediaInfo> = currentQueueClaim().model

    /** The line's position mapped back to a track, or null when nothing is playing. */
    private fun clockReading(generation: Long): ClockReading? {
        val audioLine = line ?: return null
        val playbackClock = clock ?: return null
        if (generation != playbackGeneration || audioLine !== line) return null
        return playbackClock.at(runCatching { audioLine.longFramePosition }.getOrDefault(0L))
    }

    @Synchronized
    private fun startPolling(generation: Long) {
        stopPolling()
        pollJob = scope.launch {
            while (isActive) {
                if (_isPlaying.value) {
                    clockReading(generation)?.let { reading -> onClockReading(reading, generation, onlyWhilePlaying = true) }
                    releaseStuckWrite(generation)
                }
                publishTransitionBlend(generation)
                delay(100)
            }
        }
    }

    /**
     * A write that has not returned for [LOST_LINE_NANOS] while nothing paused it is held by a line
     * whose device is gone: playback would hang, showing PLAYING, until the user seeks or skips.
     * Stopping the line returns the write short, which the render loop takes as the device lost.
     * Done on a thread of its own: a dead device may hold the stop as well.
     */
    private fun releaseStuckWrite(generation: Long): Unit = synchronized(playbackLock) {
        val startedAt = writeStartedAt
        if (generation != playbackGeneration || startedAt == 0L || pauseRequested) return
        if (System.nanoTime() - startedAt < LOST_LINE_NANOS) return
        val stuck = line ?: return
        writeStartedAt = 0L
        thread(name = "release-stuck-audio-line", isDaemon = true) {
            runCatching {
                stuck.stop()
                stuck.flush()
            }
        }
    }

    private fun onClockReading(reading: ClockReading, generation: Long, onlyWhilePlaying: Boolean = false) {
        synchronized(queueOperationLock) {
            synchronized(playbackLock) {
                if (generation != playbackGeneration || (onlyWhilePlaying && (pauseRequested || !_isPlaying.value))) return
                val current = currentQueueModel().currentItem ?: return
                if (reading.deckSequence == publishedDeckSequence) {
                    if (reading.mediaId == current.id) _position.value = reading.positionMs
                    return
                }
                publishTransitionSwap(reading, generation)
            }
        }
    }

    private fun syncAudibleSelection() {
        val generation = playbackGeneration
        clockReading(generation)?.let { onClockReading(it, generation) }
    }

    /**
     * The blend reached the point where the incoming track becomes the current one: advance the
     * queue through the one publication path, without restarting playback, and count the new
     * selection. When the queue no longer has that track next, the blend is abandoned instead.
     */
    private fun publishTransitionSwap(reading: ClockReading, generation: Long) {
        synchronized(queueOperationLock) {
            if (!isPlaybackCurrent(generation)) return
            val model = currentQueueModel()
            val current = model.currentItem ?: return
            if (reading.deckSequence <= publishedDeckSequence) return
            val next = model.next(repeat = false)
            if (next.currentIndex == model.currentIndex || next.currentItem?.id != reading.mediaId) {
                mixer?.abandonBlend(keepDeckSequence = publishedDeckSequence)
                return
            }
            publishedDeckSequence = reading.deckSequence
            armedPlan = null
            mutateQueue(invalidatesPlaybackClaim = true) { it.next(repeat = false) }
            seekOffsetMs = reading.positionMs
            _position.value = reading.positionMs
            mixer?.audibleDurationMs?.takeIf { it > 0L }?.let { _duration.value = it }
            // Last, so observers reading currentMedia on this change already see the new track.
            _playbackOccurrence.advancePlaybackOccurrence()
        }
    }

    /**
     * What the listener hears of a blend, from the line's position against the mixer's blend
     * frames. The two tracks are looked up in the queue by the ids of the blend's plan: the queue
     * has moved on at the swap, but both stay in it until the blend ends.
     */
    private fun publishTransitionBlend(generation: Long): Unit = synchronized(queueOperationLock) {
        if (!isPlaybackCurrent(generation)) return
        val frame = line?.let { runCatching { it.longFramePosition }.getOrNull() }
        val heard = if (_isPlaying.value && frame != null) mixer?.blendAt(frame) else null
        if (heard == null) {
            _transitionBlend.value = null
            return
        }
        val items = currentQueueModel().items
        val outgoing = items.firstOrNull { it.id == heard.plan.outgoingMediaId }
        val incoming = items.firstOrNull { it.id == heard.plan.incomingMediaId }
        _transitionBlend.value = if (outgoing != null && incoming != null) {
            TransitionBlend(outgoing, incoming, heard.plan, heard.elapsedMs)
        } else {
            null
        }
    }

    @Synchronized
    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        _transitionBlend.value = null
    }

    private fun stopPollingIfCurrent(generation: Long) {
        synchronized(playbackLock) {
            if (generation == playbackGeneration) stopPolling()
        }
    }

    private fun isPlaybackCurrent(generation: Long): Boolean =
        synchronized(playbackLock) { generation == playbackGeneration }

    /** Waits while paused; false once the session has ended or the thread was interrupted. */
    private fun awaitPauseRelease(generation: Long): Boolean {
        pauseLock.lock()
        try {
            while (pauseRequested && generation == playbackGeneration && !Thread.currentThread().isInterrupted) {
                try {
                    pauseCondition.await(100, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        } finally {
            pauseLock.unlock()
        }
        return generation == playbackGeneration && !Thread.currentThread().isInterrupted
    }

    private fun signalPauseStateChanged() {
        pauseLock.lock()
        try {
            pauseCondition.signalAll()
        } finally {
            pauseLock.unlock()
        }
    }

    private fun beginPlaybackSession(): Long {
        val generation = synchronized(playbackLock) {
            playbackGeneration += 1
            pauseRequested = false
            resolveJob?.cancel()
            resolveJob = null
            stopPlaybackLocked()
            playbackGeneration
        }
        signalPauseStateChanged()
        stopPolling()
        return generation
    }

    private fun cancelPlaybackSession() {
        synchronized(playbackLock) {
            playbackGeneration += 1
            pauseRequested = false
            resolveJob?.cancel()
            resolveJob = null
            stopPlaybackLocked()
        }
        signalPauseStateChanged()
        stopPolling()
    }

    private fun stopPlaybackLocked() {
        val threadToStop = playbackThread
        val mixerToClose = mixer
        val lineToClose = line

        playbackThread = null
        mixer = null
        clock = null
        publishedDeckSequence = 0L
        line = null
        pauseRequested = false
        preparingPlan = null

        if (threadToStop !== Thread.currentThread()) {
            threadToStop?.interrupt()
        }
        try {
            lineToClose?.flush()
            lineToClose?.stop()
            lineToClose?.close()
        } catch (_: Exception) {
        }
        try {
            // A running worker closes its local mixer in runPlayback's finally block. Closing
            // it here races native reads and can park the UI/SMTC caller on decoder cleanup.
            if (threadToStop == null) mixerToClose?.close()
        } catch (_: Exception) {
        }
    }

    private fun applyVolumeToLine(targetLine: SourceDataLine?, volume: Float = _volume.value) {
        val audioLine = targetLine ?: return
        val safeVolume = normalizePlayerVolume(volume)
        runCatching {
            when {
                audioLine.isControlSupported(FloatControl.Type.MASTER_GAIN) -> {
                    val control = audioLine.getControl(FloatControl.Type.MASTER_GAIN) as FloatControl
                    val gain = if (safeVolume <= 0f) {
                        control.minimum
                    } else {
                        (20f * log10(safeVolume)).coerceIn(control.minimum, control.maximum)
                    }
                    control.value = gain
                }
                audioLine.isControlSupported(FloatControl.Type.VOLUME) -> {
                    val control = audioLine.getControl(FloatControl.Type.VOLUME) as FloatControl
                    control.value = (control.minimum + (control.maximum - control.minimum) * safeVolume)
                        .coerceIn(control.minimum, control.maximum)
                }
            }
        }
    }

    private fun openAndPlay(
        generation: Long,
        selectionRevision: Long,
        media: MediaInfo,
        streamUrl: String,
        startMs: Long,
    ) {
        if (!queueState.isPlaybackClaimCurrent(selectionRevision, media)) return
        val thread = Thread(
            { runPlayback(generation, media, streamUrl, startMs) },
            "JvmMediaPlayer-audio-$generation",
        ).apply { isDaemon = true }

        synchronized(playbackLock) {
            if (generation != playbackGeneration) return
            pauseRequested = false
            stopPlaybackLocked()
            playbackThread = thread
        }

        thread.start()
        startPolling(generation)
    }

    private fun runPlayback(generation: Long, media: MediaInfo, streamUrl: String, startMs: Long) {
        if (!isPlaybackCurrent(generation)) return
        var deckMixer: DeckMixer? = null
        var audioLine: SourceDataLine? = null
        var completedNaturally = false
        var outputLost = false
        var streamInterrupted = false

        try {
            // 每次开流都重新读设置：换设备后当前这首也要跟着走，而不是等下一首。
            val deviceId = settings.getString(
                SettingKeys.AUDIO_OUTPUT_DEVICE,
                SYSTEM_DEFAULT_AUDIO_OUTPUT_ID,
            )
            // FFmpeg seeks the decoder itself, so nothing discards PCM bytes at the head of the
            // stream to approximate a seek; that approximation could misalign the channels.
            var decoded = FfmpegAudioSource.open(streamUrl, startMs, forcedChannels = OutputChannels)
            if (!isPlaybackCurrent(generation)) {
                decoded.close()
                return
            }
            audioLine = try {
                openAudioOutputLine(decoded.format, deviceId)
            } catch (rateRefused: Exception) {
                if (rateRefused !is LineUnavailableException &&
                    rateRefused !is IllegalArgumentException
                ) {
                    decoded.close()
                    throw rateRefused
                }
                // A master can carry a rate no output line will take. Resampling costs one
                // reopen and keeps the track playing; failing here would look like silence.
                System.err.println(
                    "JvmMediaPlayer: no line for ${decoded.format}, " +
                        "resampling to ${FfmpegAudioSource.FallbackSampleRate} Hz",
                )
                decoded.close()
                decoded = FfmpegAudioSource.open(
                    streamUrl,
                    startMs,
                    FfmpegAudioSource.FallbackSampleRate,
                    OutputChannels,
                )
                try {
                    openAudioOutputLine(decoded.format, deviceId)
                } catch (failure: Exception) {
                    decoded.close()
                    throw failure
                }
            }
            applyVolumeToLine(audioLine)
            val playbackClock = PlaybackClock(decoded.sampleRate)
            deckMixer = DeckMixer(decoded, media.id, startMs, playbackClock)
            deckMixer.armedPlan = armedPlan?.takeIf { it.outgoingMediaId == media.id }

            synchronized(playbackLock) {
                if (generation != playbackGeneration) return
                line = audioLine
                mixer = deckMixer
                clock = playbackClock
            }

            val channels = deckMixer.channels
            val block = FloatArray(BLOCK_FRAMES * channels)
            val bytes = ByteArray(BLOCK_FRAMES * channels * 2)
            audioLine.start()
            // Published only while this session is still the current one. A pause, seek or skip
            // that came while the stream opened has published its own state and ended this
            // session; writing PLAYING over it left a player that showed playing with nothing
            // behind it, and a play button that did nothing.
            val published = synchronized(queueOperationLock) {
                synchronized(playbackLock) {
                    if (generation != playbackGeneration) return@synchronized false
                    decoded.durationMs.takeIf { it > 0L }?.let { _duration.value = it }
                    seekOffsetMs = startMs
                    _position.value = startMs
                    _isPlaying.value = true
                    _state.value = PlayerState.PLAYING
                    true
                }
            }
            if (!published) return

            while (!Thread.currentThread().isInterrupted && isPlaybackCurrent(generation)) {
                if (!awaitPauseRelease(generation)) break
                if (!audioLine.isRunning) audioLine.start()
                val frames = deckMixer.render(block, BLOCK_FRAMES)
                if (frames == 0) {
                    if (deckMixer.endedOnReadFailure) streamInterrupted = true else completedNaturally = true
                    break
                }
                if (!isPlaybackCurrent(generation)) break
                writeStartedAt = System.nanoTime()
                val written = try {
                    writeFully(
                        line = audioLine,
                        bytes = bytes,
                        length = floatToPcm16(block, frames, channels, bytes),
                        paused = { pauseRequested },
                        awaitResume = {
                            writeStartedAt = 0L
                            awaitPauseRelease(generation).also { resumed ->
                                if (resumed && !audioLine.isRunning) audioLine.start()
                                writeStartedAt = System.nanoTime()
                            }
                        },
                    )
                } finally {
                    writeStartedAt = 0L
                }
                if (written == WriteOutcome.Ended) break
                if (written == WriteOutcome.Short) {
                    // Cut short with nothing to explain it (no pause, the session still current):
                    // the device went away. Decoding on would run the rest of the track at CPU
                    // speed into a dead line and call it finished.
                    if (isPlaybackCurrent(generation) && !pauseRequested) outputLost = true
                    break
                }
                deckMixer.planNeedingIncoming(PREPARE_LEAD_MS)?.let { plan ->
                    prepareIncoming(generation, deckMixer, plan)
                }
            }

            if ((completedNaturally || streamInterrupted) && isPlaybackCurrent(generation)) {
                audioLine.drain()
                // A delayed polling coroutine must not lose the final hand-over before the
                // clock is detached below and natural completion advances the queue again.
                playbackClock.at(audioLine.longFramePosition)?.let { onClockReading(it, generation) }
            }
        } catch (e: Throwable) {
            // Throwable, not Exception: a decoder SPI that fails to initialise throws
            // ExceptionInInitializerError from the first read(), which is an Error. If it got
            // past this handler, the playback thread would die with the state flows still
            // reading PLAYING, and the UI would keep advancing its progress bar over silence
            // instead of reporting a failure.
            synchronized(playbackLock) {
                if (generation == playbackGeneration) {
                    System.err.println("JvmMediaPlayer failed to play audio stream: ${e.javaClass.name}: ${e.message}")
                    _state.value = PlayerState.ERROR
                    _isPlaying.value = false
                    stopPolling()
                }
            }
        } finally {
            try {
                audioLine?.stop()
                audioLine?.close()
            } catch (_: Exception) {
            }
            try {
                deckMixer?.close()
            } catch (_: Exception) {
            }
            synchronized(playbackLock) {
                if (generation == playbackGeneration) {
                    if (line === audioLine) line = null
                    if (mixer === deckMixer) {
                        mixer = null
                        clock = null
                    }
                    if (playbackThread === Thread.currentThread()) playbackThread = null
                }
            }
        }

        if ((streamInterrupted || outputLost) && isPlaybackCurrent(generation)) {
            if (outputLost) System.err.println("JvmMediaPlayer: the audio output stopped taking audio")
            stopPollingIfCurrent(generation)
            // The same reopen as a dropped stream, on a fresh line: on the chosen device if it is
            // back, otherwise on the system default.
            reopenAfterInterruption(generation)
            return
        }

        if (completedNaturally && isPlaybackCurrent(generation)) {
            stopPollingIfCurrent(generation)
            synchronized(queueOperationLock) {
                if (!isPlaybackCurrent(generation)) return@synchronized
                // Paused while the last half second drained: the track stays current and paused
                // where it stopped, and play() plays that tail before the queue moves on, rather
                // than the next track starting over the pause.
                if (pauseRequested) return@synchronized
                _isPlaying.value = false
                seekOffsetMs = 0L
                val previous = currentQueueModel()
                val next = mutateQueue(invalidatesPlaybackClaim = true) { it.next(repeat = false) }
                if (next.model.currentIndex != previous.currentIndex) {
                    onTrackChanged(next, autoplay = true)
                } else if (queueState.isPlaybackClaimCurrent(
                        next.selectionRevision,
                        next.model.currentItem,
                    )
                ) {
                    _position.value = maxOf(_position.value, _duration.value, 0L)
                    _state.value = PlayerState.ENDED
                }
            }
        }
    }

    /**
     * The stream stopped before its track did: a dropped connection, a read that timed out, or a
     * link that expired while paused. Ending the track there played the next one early, or ended
     * the queue at what looked like the track's end. The track opens again where it stopped, with
     * a fresh link, as the same selection; one that keeps failing without getting further stops in
     * ERROR at that point, where play() takes it up again.
     */
    private fun reopenAfterInterruption(generation: Long) {
        synchronized(queueOperationLock) {
            if (!isPlaybackCurrent(generation)) return
            val claim = currentQueueClaim()
            val current = claim.model.currentItem ?: return
            val position = _position.value.coerceAtLeast(0L)
            seekOffsetMs = position
            // Paused meanwhile: play() opens the stream again from here.
            if (pauseRequested) return
            if (streamReopens.allow(claim.selectionRevision, position)) {
                System.err.println("JvmMediaPlayer: the stream stopped at $position ms; opening it again")
                resolveAndPlay(current, position, claim.selectionRevision)
            } else {
                System.err.println("JvmMediaPlayer: the stream keeps stopping at $position ms")
                _isPlaying.value = false
                _state.value = PlayerState.ERROR
            }
        }
    }

    /**
     * Opens the incoming track of [plan] on an IO thread, in the outgoing track's own sample rate
     * and channel count, and hands it to [deckMixer]. A failure just means no blend: the mixer
     * lets the outgoing track play out when the blend's start arrives with nothing to blend in.
     */
    private fun prepareIncoming(generation: Long, deckMixer: DeckMixer, plan: TransitionPlan) {
        synchronized(playbackLock) {
            if (generation != playbackGeneration || mixer !== deckMixer) return
            val request = PreparingTransition(plan, publishedDeckSequence)
            // A failure is tried only once for this occurrence. An equal plan on the next
            // occurrence (including repeated copies of one song) must still open its decoder.
            if (preparingPlan == request) return
            preparingPlan = request
        }
        scope.launch(Dispatchers.IO) {
            val url = runCatching { quietResolver.resolve(plan.incomingMediaId) }.getOrNull()
            if (url == null || !isPlaybackCurrent(generation)) return@launch
            val source = runCatching {
                // Decoded from the start and skipped to the entry rather than seeked. The entry is
                // a downbeat analysis found by decoding from the start, and a seek into an MP3
                // lands up to a frame away from it, which is heard as a flam against the other
                // track.
                FfmpegAudioSource.open(url, 0L, deckMixer.sampleRate, deckMixer.channels).also { opened ->
                    try {
                        opened.skip(plan.incomingEntryMs * deckMixer.sampleRate / 1_000L)
                    } catch (failure: Throwable) {
                        opened.close()
                        throw failure
                    }
                }
            }.onFailure { failure ->
                System.err.println("JvmMediaPlayer: next track not opened for the blend: ${failure.message}")
            }.getOrNull() ?: return@launch
            if (!isPlaybackCurrent(generation) || mixer !== deckMixer) {
                source.close()
                return@launch
            }
            deckMixer.offerIncoming(plan, source)
        }
    }

    private fun resolveAndPlay(
        media: MediaInfo,
        startMs: Long = seekOffsetMs.coerceAtLeast(0L),
        selectionRevision: Long = currentQueueClaim().selectionRevision,
        onPrepared: () -> Unit = {},
    ) {
        if (!queueState.isPlaybackClaimCurrent(selectionRevision, media)) return
        val generation = beginPlaybackSession()
        _isPlaying.value = false
        _state.value = PlayerState.BUFFERING
        onPrepared()

        val job = scope.launch {
            val streamUrl = resolver.resolve(media.id)
            if (!isPlaybackCurrent(generation) ||
                !queueState.isPlaybackClaimCurrent(selectionRevision, media)
            ) return@launch
            if (streamUrl == null) {
                _state.value = PlayerState.ERROR
                return@launch
            }
            openAndPlay(
                generation = generation,
                selectionRevision = selectionRevision,
                media = media,
                streamUrl = streamUrl,
                startMs = startMs.coerceAtLeast(0L),
            )
        }

        synchronized(playbackLock) {
            if (generation == playbackGeneration) {
                resolveJob = job
            } else {
                job.cancel()
            }
        }
    }

    private fun onTrackChanged(claim: JvmQueueClaim<MediaInfo>, autoplay: Boolean) {
        val snapshot = claim.model
        if (!queueState.isPlaybackClaimCurrent(claim.selectionRevision, snapshot.currentItem)) return
        val current = snapshot.currentItem
        _position.value = 0L
        seekOffsetMs = 0L
        when {
            current == null -> {
                cancelPlaybackSession()
                _state.value = PlayerState.IDLE
                _isPlaying.value = false
            }
            autoplay -> resolveAndPlay(
                media = current,
                startMs = 0L,
                selectionRevision = claim.selectionRevision,
                onPrepared = { _playbackOccurrence.advancePlaybackOccurrence() },
            )
            else -> {
                cancelPlaybackSession()
                _isPlaying.value = false
                _state.value = PlayerState.PAUSED
                _playbackOccurrence.advancePlaybackOccurrence()
            }
        }
    }

    /**
     * After a queue change that keeps the current track playing: a plan for a pair that is no
     * longer current-and-next is dropped, and a blend towards a track that is no longer next is
     * abandoned, keeping the track the queue says is current.
     */
    private fun revalidateTransition() {
        val model = currentQueueModel()
        val current = model.currentItem
        val next = model.next(repeat = false).takeIf { it.currentIndex != model.currentIndex }?.currentItem
        val plan = armedPlan
        if (plan != null && (plan.outgoingMediaId != current?.id || plan.incomingMediaId != next?.id)) {
            armedPlan = null
            mixer?.armedPlan = null
        }
        val deckMixer = mixer ?: return
        val incoming = deckMixer.blendIncomingMediaId ?: return
        if (current != null && incoming != next?.id && incoming != current.id) {
            deckMixer.abandonBlend(keepDeckSequence = publishedDeckSequence)
        }
    }

    // ── PlatformPlayer implementation ──

    override fun play() {
        if (_isPlaying.value) return
        if (_state.value == PlayerState.BUFFERING) return
        val replayingEndedItem = _state.value == PlayerState.ENDED
        if (replayingEndedItem) {
            seekOffsetMs = 0L
            _position.value = 0L
        }
        val resumed = synchronized(playbackLock) {
            val thread = playbackThread
            val currentLine = line
            if (_state.value == PlayerState.PAUSED &&
                pauseRequested &&
                thread != null &&
                thread.isAlive &&
                currentLine != null
            ) {
                pauseRequested = false
                currentLine.start()
                _isPlaying.value = true
                _state.value = PlayerState.PLAYING
                true
            } else {
                false
            }
        }
        if (resumed) {
            signalPauseStateChanged()
            startPolling(playbackGeneration)
            return
        }
        synchronized(queueOperationLock) {
            val claim = currentQueueClaim()
            claim.model.currentItem?.let {
                if (replayingEndedItem) _playbackOccurrence.advancePlaybackOccurrence()
                resolveAndPlay(it, _position.value.coerceAtLeast(0L), claim.selectionRevision)
            }
        }
    }

    override fun pause() {
        if (!_isPlaying.value && _state.value != PlayerState.BUFFERING) return
        syncAudibleSelection()
        seekOffsetMs = _position.value
        if (mixer?.blendIncomingMediaId != null) {
            // The line may already buffer a future swap. Discard that mixed output on pause;
            // resuming opens only the selection actually heard, from its saved position.
            cancelPlaybackSession()
            _isPlaying.value = false
            _state.value = PlayerState.PAUSED
            return
        }
        val pausedActivePlayback = synchronized(playbackLock) {
            val currentLine = line
            val thread = playbackThread
            if (_isPlaying.value && currentLine != null && thread != null && thread.isAlive) {
                pauseRequested = true
                currentLine.stop()
                mixer?.abandonBlend(keepDeckSequence = publishedDeckSequence)
                _isPlaying.value = false
                _state.value = PlayerState.PAUSED
                stopPolling()
                true
            } else {
                false
            }
        }
        if (pausedActivePlayback) {
            signalPauseStateChanged()
            return
        }
        cancelPlaybackSession()
        _isPlaying.value = false
        _state.value = PlayerState.PAUSED
    }

    override fun togglePlayPause() {
        if (_isPlaying.value) pause() else play()
    }

    override fun seekTo(positionMs: Long) {
        synchronized(queueOperationLock) {
            syncAudibleSelection()
            val durationMs = _duration.value
            seekOffsetMs = if (durationMs > 0L) positionMs.coerceIn(0L, durationMs) else positionMs.coerceAtLeast(0L)
            _position.value = seekOffsetMs
            markPositionDiscontinuity()
            if (_state.value == PlayerState.ENDED && (durationMs <= 0L || seekOffsetMs < durationMs)) {
                _state.value = PlayerState.PAUSED
            }
            val claim = currentQueueClaim()
            val current = claim.model.currentItem
            if (current != null && (_isPlaying.value || _state.value == PlayerState.BUFFERING)) {
                resolveAndPlay(current, seekOffsetMs, claim.selectionRevision)
            } else if (current != null && _state.value == PlayerState.PAUSED && playbackThread != null) {
                cancelPlaybackSession()
                _isPlaying.value = false
                _state.value = PlayerState.PAUSED
            }
        }
    }

    override fun seekToPrevious() {
        synchronized(queueOperationLock) {
            val autoplay = _isPlaying.value || _state.value == PlayerState.BUFFERING
            val previous = currentQueueModel()
            if (previous.positionInPlayOrder <= 0) return
            val next = mutateQueue(invalidatesPlaybackClaim = true) { it.previous(repeat = false) }
            if (next.model.currentIndex != previous.currentIndex) onTrackChanged(next, autoplay)
        }
    }

    override fun seekToNext() {
        synchronized(queueOperationLock) {
            val autoplay = _isPlaying.value || _state.value == PlayerState.BUFFERING
            val previous = currentQueueModel()
            val next = mutateQueue(invalidatesPlaybackClaim = true) { it.next(repeat = false) }
            if (next.model.currentIndex != previous.currentIndex) {
                onTrackChanged(next, autoplay)
            } else if (autoplay && queueState.isPlaybackClaimCurrent(
                    next.selectionRevision,
                    next.model.currentItem,
                )
            ) {
                syncAudibleSelection()
                seekOffsetMs = _position.value
                cancelPlaybackSession()
                _isPlaying.value = false
                _state.value = PlayerState.ENDED
            }
        }
    }

    override fun setQueue(items: List<MediaInfo>, startIndex: Int) {
        synchronized(queueOperationLock) {
            val claim = mutateQueue(invalidatesPlaybackClaim = true) { PlayQueue.of(items, startIndex, shuffle = it.shuffleEnabled) }
            onTrackChanged(claim, autoplay = true)
        }
    }

    override fun restoreQueue(items: List<MediaInfo>, startIndex: Int, positionMs: Long, shuffle: Boolean, playOrder: List<Int>?) {
        // 恢复队列但不自动播放（默认实现的 setQueue→pause 存在异步竞态：
        // resolveAndPlay 解析完成晚于 pause，会照样出声）。play() 时会从
        // seekOffsetMs 起播（openAndPlay 尊重该偏移）。
        synchronized(queueOperationLock) {
            val claim = mutateQueue(invalidatesPlaybackClaim = true) { PlayQueue.restore(items, startIndex, shuffle, playOrder) }
            onTrackChanged(claim, autoplay = false)
            seekOffsetMs = positionMs.coerceAtLeast(0L)
            _position.value = seekOffsetMs
        }
    }

    override fun addToQueue(item: MediaInfo) {
        synchronized(queueOperationLock) {
            mutateQueue(invalidatesPlaybackClaim = false) { it.addItem(item) }
            revalidateTransition()
        }
    }

    override fun clearQueue() {
        synchronized(queueOperationLock) {
            val claim = mutateQueue(invalidatesPlaybackClaim = true) { it.clear() }
            onTrackChanged(claim, autoplay = false)
        }
    }

    override fun skipToIndex(index: Int) {
        synchronized(queueOperationLock) {
            val autoplay = _isPlaying.value || _state.value == PlayerState.BUFFERING
            val previous = currentQueueModel()
            val itemIndex = previous.playOrder.getOrNull(index) ?: return@synchronized
            if (itemIndex == previous.currentIndex) return@synchronized
            val claim = mutateQueue(invalidatesPlaybackClaim = true) { queue ->
                queue.skipTo(itemIndex)
            }
            onTrackChanged(claim, autoplay)
        }
    }

    override fun removeFromQueue(position: Int) {
        synchronized(queueOperationLock) {
            val previous = currentQueueModel()
            val itemIndex = previous.playOrder.getOrNull(position) ?: return@synchronized
            if (itemIndex != previous.currentIndex) {
                // The current track keeps playing; only the rows around it change.
                mutateQueue(invalidatesPlaybackClaim = false) { it.removeAtPlayOrderPosition(position) }
                revalidateTransition()
                return@synchronized
            }
            val autoplay = _isPlaying.value || _state.value == PlayerState.BUFFERING
            val claim = mutateQueue(invalidatesPlaybackClaim = true) { it.removeAtPlayOrderPosition(position) }
            onTrackChanged(claim, autoplay && claim.model.currentItem != null)
        }
    }

    override fun moveInQueue(from: Int, to: Int) {
        synchronized(queueOperationLock) {
            mutateQueue(invalidatesPlaybackClaim = false) { it.movePlayOrderPosition(from, to) }
            revalidateTransition()
        }
    }

    override fun setShuffleEnabled(enabled: Boolean) {
        synchronized(queueOperationLock) {
            mutateQueue(invalidatesPlaybackClaim = false) { it.setShuffle(enabled) }
            revalidateTransition()
        }
    }

    override fun setVolume(volume: Float) {
        applyVolume(volume, settings) { safeVolume ->
            synchronized(playbackLock) {
                applyVolumeToLine(line, safeVolume)
            }
        }
    }

    override val transitionCapability: TransitionCapability = TransitionCapability.TEMPO_MATCHED

    override fun armTransition(plan: TransitionPlan) {
        synchronized(queueOperationLock) {
            val model = currentQueueModel()
            val next = model.next(repeat = false).takeIf { it.currentIndex != model.currentIndex }
            if (model.currentItem?.id != plan.outgoingMediaId || next?.currentItem?.id != plan.incomingMediaId) {
                return
            }
            armedPlan = plan
            mixer?.let { deckMixer ->
                deckMixer.armTransition(plan, publishedDeckSequence)
            }
        }
    }

    override fun disarmTransition() {
        synchronized(queueOperationLock) {
            armedPlan = null
            mixer?.let { deckMixer ->
                // A running blend owns its plan independently; this withdraws only a future one.
                deckMixer.armedPlan = null
            }
        }
    }

    override fun release() {
        cancelPlaybackSession()
        scope.cancel()
    }

    private companion object {
        const val BLOCK_FRAMES = 2_048

        /** How long before a blend its incoming track is opened: a CDN round trip plus a skip. */
        const val PREPARE_LEAD_MS = 12_000L
    }
}

internal data class JvmQueuePublication<T>(
    val items: List<T>,
    val currentIndex: Int,
    val currentMedia: T?,
    val shuffleEnabled: Boolean,
)

internal fun <T> PlayQueue<T>.asJvmQueuePublication(): JvmQueuePublication<T> =
    JvmQueuePublication(
        items = itemsInPlayOrder,
        currentIndex = positionInPlayOrder,
        currentMedia = currentItem,
        shuffleEnabled = shuffleEnabled,
    )

internal data class JvmQueueClaim<T>(
    val model: PlayQueue<T>,
    val revision: Long,
    val selectionRevision: Long,
)

/** Serializes queue mutation and publication as one atomic operation. */
internal class JvmQueueState<T>(initial: PlayQueue<T> = PlayQueue.empty()) {
    private val lock = Any()
    private var model = initial
    private var revision = 0L
    private var selectionRevision = 0L

    fun mutateAndPublish(
        invalidatesPlaybackClaim: Boolean,
        block: (PlayQueue<T>) -> PlayQueue<T>,
        publish: (PlayQueue<T>) -> Unit,
    ): JvmQueueClaim<T> = synchronized(lock) {
        check(revision != Long.MAX_VALUE) { "JVM queue revision exhausted" }
        if (invalidatesPlaybackClaim) {
            check(selectionRevision != Long.MAX_VALUE) { "JVM selection revision exhausted" }
            selectionRevision += 1L
        }
        model = block(model)
        revision += 1L
        publish(model)
        JvmQueueClaim(model, revision, selectionRevision)
    }

    fun current(): JvmQueueClaim<T> = synchronized(lock) {
        JvmQueueClaim(model, revision, selectionRevision)
    }

    fun isPlaybackClaimCurrent(expectedSelectionRevision: Long, expectedMedia: T?): Boolean =
        synchronized(lock) {
            selectionRevision == expectedSelectionRevision && model.currentItem == expectedMedia
        }
}

/**
 * How often one selection may open its stream again after it stopped short: a few times in a row,
 * and again once it has played on for a while, so a flaky connection recovers and a dead one does
 * not loop.
 */
internal class StreamReopenBudget(
    private val limit: Int = 3,
    private val progressMs: Long = 10_000L,
) {
    private var selectionRevision: Long? = null
    private var lastPositionMs = 0L
    private var used = 0

    @Synchronized
    fun allow(selectionRevision: Long, positionMs: Long): Boolean {
        if (selectionRevision != this.selectionRevision || positionMs >= lastPositionMs + progressMs) {
            this.selectionRevision = selectionRevision
            used = 0
        }
        lastPositionMs = positionMs
        used += 1
        return used <= limit
    }
}

/**
 * The channel count every track is decoded to. Java Sound's Windows backend offers lines of one
 * or two channels only and refuses more, so a 5.1 master (NetEase's surround tiers) failed to
 * play at all; FFmpeg downmixes it instead, and mono plays on both sides as before.
 */
private const val OutputChannels = 2

/** How one [writeFully] went. */
internal enum class WriteOutcome {
    /** All of it reached the line. */
    Written,

    /** Cut short with no pause pending: the session was stopped, or the device went away. */
    Short,

    /** The session ended while paused. */
    Ended,
}

/**
 * Writes [length] bytes to [line]. A pause stops the line, and the write in progress returns short:
 * the rest is written once [awaitResume] says playback goes on, so a pause neither drops up to a
 * block of audio nor leaves the clock ahead of what was heard. A short write with no pause pending
 * is reported as such: the caller tells a stopped session from a lost device.
 */
internal fun writeFully(
    line: SourceDataLine,
    bytes: ByteArray,
    length: Int,
    paused: () -> Boolean,
    awaitResume: () -> Boolean,
): WriteOutcome {
    var offset = 0
    while (offset < length) {
        offset += line.write(bytes, offset, length - offset).coerceAtLeast(0)
        if (offset >= length) return WriteOutcome.Written
        if (!paused()) return WriteOutcome.Short
        if (!awaitResume()) return WriteOutcome.Ended
    }
    return WriteOutcome.Written
}

/** How long one write may block before its line counts as lost: several times any line's buffer. */
private const val LOST_LINE_NANOS = 2_000_000_000L
