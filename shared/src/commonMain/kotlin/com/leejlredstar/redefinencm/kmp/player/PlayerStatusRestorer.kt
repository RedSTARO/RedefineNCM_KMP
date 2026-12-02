package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.data.PlayerStatus
import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed interface PlayerStatusRestoreState {
    data object Loading : PlayerStatusRestoreState
    data class Restored(val status: PlayerStatus?) : PlayerStatusRestoreState
    data class Failed(val message: String) : PlayerStatusRestoreState
}

/** Restores the paused queue in process scope, before Android can expose its media session. */
class PlayerStatusRestorer internal constructor(
    private val awaitSettings: suspend () -> Unit,
    private val playerProvider: () -> PlatformPlayer,
    private val statusLoader: suspend () -> Result<PlayerStatus?>,
    private val onReady: () -> Unit,
    private val playerDispatcher: CoroutineDispatcher,
    workerDispatcher: CoroutineDispatcher,
) {
    private val scope = CoroutineScope(SupervisorJob() + workerDispatcher)
    private val mutableState = MutableStateFlow<PlayerStatusRestoreState>(PlayerStatusRestoreState.Loading)
    val state: StateFlow<PlayerStatusRestoreState> = mutableState.asStateFlow()

    private val attemptLock = Mutex()
    private var appliedQueue: PlayerStatusRestoreState.Restored? = null
    private var attempt = startAttempt()

    private fun startAttempt() = scope.async {
        mutableState.value = PlayerStatusRestoreState.Loading
        val outcome = try {
            val restored = appliedQueue ?: restoreQueue().also { appliedQueue = it }
            // The view model observes this state, but must not be constructed after a failed read.
            withContext(playerDispatcher) { onReady() }
            restored
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            PlayerStatusRestoreState.Failed(failure.message ?: strings.playerStatusRestoreFailed)
        }
        mutableState.value = outcome
        outcome
    }

    private suspend fun restoreQueue(): PlayerStatusRestoreState.Restored {
        awaitSettings()
        val player = withContext(playerDispatcher) { playerProvider() }
        val status = statusLoader().getOrThrow()
        if (status != null) {
            val items = status.playlist.map { persisted ->
                MediaInfo(
                    id = persisted.id,
                    title = persisted.title,
                    artist = persisted.artist,
                    albumTitle = persisted.albumTitle,
                    artworkUri = persisted.artworkUri,
                    placeholderUri = playbackPlaceholderUri(persisted.id),
                    duration = persisted.duration,
                    sourceId = persisted.sourceId,
                )
            }
            withContext(playerDispatcher) {
                if (player.queueSnapshot.value.items.isEmpty()) {
                    player.restoreQueue(
                        items = items,
                        startIndex = if (items.isEmpty()) 0 else status.index.coerceIn(0, items.lastIndex),
                        positionMs = status.position,
                        shuffle = status.isShuffling,
                        playOrder = status.playOrder,
                    )
                }
            }
        }
        return PlayerStatusRestoreState.Restored(status)
    }

    /** Only an explicit retry replaces a failed attempt; concurrent waiters share each attempt. */
    suspend fun awaitRestored(retryFailed: Boolean = false): PlayerStatusRestoreState {
        val current = attemptLock.withLock {
            if (retryFailed && attempt.isCompleted && state.value is PlayerStatusRestoreState.Failed) {
                attempt = startAttempt()
            }
            attempt
        }
        return current.await()
    }
}
