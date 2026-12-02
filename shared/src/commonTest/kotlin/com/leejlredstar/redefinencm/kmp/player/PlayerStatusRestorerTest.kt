package com.leejlredstar.redefinencm.kmp.player

import com.leejlredstar.redefinencm.kmp.data.PersistedMediaItem
import com.leejlredstar.redefinencm.kmp.data.PlayerStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class PlayerStatusRestorerTest {
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun settingsMustLoadBeforeAnyPlaybackDependencyIsCreated() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val loaded = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val restorer = PlayerStatusRestorer(
            awaitSettings = { loaded.await(); events += "settings" },
            playerProvider = {
                events += "player"
                InMemoryPlatformPlayer(scope = backgroundScope)
            },
            statusLoader = { events += "queue"; Result.success(null) },
            onReady = { events += "ready" },
            playerDispatcher = dispatcher,
            workerDispatcher = dispatcher,
        )

        assertTrue(events.isEmpty())
        assertIs<PlayerStatusRestoreState.Loading>(restorer.state.value)
        loaded.complete(Unit)
        assertIs<PlayerStatusRestoreState.Restored>(restorer.awaitRestored())
        assertEquals(listOf("settings", "player", "queue", "ready"), events)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedSettingsNeverCreateAClientOrPlayerUsingDefaults() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val restorer = PlayerStatusRestorer(
            awaitSettings = { error("settings unreadable") },
            playerProvider = { error("player must not be created") },
            statusLoader = { error("repository must not be created") },
            onReady = { error("UI must not be created") },
            playerDispatcher = dispatcher,
            workerDispatcher = dispatcher,
        )

        val failure = assertIs<PlayerStatusRestoreState.Failed>(restorer.awaitRestored())
        assertEquals("settings unreadable", failure.message)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failedQueueReadNeverExposesReadyAndConcurrentRetrySharesOneAttempt() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val unblock = CompletableDeferred<Unit>()
        var reads = 0
        var readyCalls = 0
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        val restorer = PlayerStatusRestorer(
            awaitSettings = {}, playerProvider = { player },
            statusLoader = {
                if (++reads == 1) Result.failure(IllegalStateException("temporary read failure"))
                else { unblock.await(); Result.success(null) }
            },
            onReady = { readyCalls += 1 }, playerDispatcher = dispatcher, workerDispatcher = dispatcher,
        )
        assertIs<PlayerStatusRestoreState.Failed>(restorer.awaitRestored())
        assertEquals(0, readyCalls)
        assertEquals(1, reads)
        val a = async(dispatcher) { restorer.awaitRestored(retryFailed = true) }
        val b = async(dispatcher) { restorer.awaitRestored(retryFailed = true) }
        unblock.complete(Unit)
        assertIs<PlayerStatusRestoreState.Restored>(a.await())
        assertEquals(a.await(), b.await())
        assertEquals(2, reads)
        assertEquals(1, readyCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun failurePublishingReadyDoesNotReapplyTheQueueOnRetry() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        var reads = 0
        var readyCalls = 0
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        val status = PlayerStatus(playlist = listOf(PersistedMediaItem(id = "1", title = "track", artist = "artist")))
        val restorer = PlayerStatusRestorer(
            awaitSettings = {}, playerProvider = { player },
            statusLoader = { reads++; Result.success(status) },
            onReady = { check(++readyCalls > 1) { "temporary initialization failure" } },
            playerDispatcher = dispatcher, workerDispatcher = dispatcher,
        )
        assertIs<PlayerStatusRestoreState.Failed>(restorer.awaitRestored())
        assertEquals("1", player.queueSnapshot.value.currentMedia?.id)
        assertIs<PlayerStatusRestoreState.Restored>(restorer.awaitRestored(retryFailed = true))
        assertEquals(1, reads)
        assertEquals(2, readyCalls)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun restoresQueueBeforeReadyAndKeepsPlaybackPaused() = runTest {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val player = InMemoryPlatformPlayer(scope = backgroundScope)
        val status = PlayerStatus(
            playlist = listOf(
                PersistedMediaItem(
                    id = "123",
                    title = "restored",
                    artist = "artist",
                    duration = 120_000,
                ),
                PersistedMediaItem(id = "qq:track-mid", title = "second", artist = "artist"),
            ),
            index = 0,
            position = 4_321,
            isPlaying = true,
        )
        var loads = 0
        val restorer = PlayerStatusRestorer(
            awaitSettings = {},
            playerProvider = { player },
            statusLoader = {
                loads += 1
                Result.success(status)
            },
            onReady = {},
            playerDispatcher = dispatcher,
            workerDispatcher = dispatcher,
        )

        val restored = restorer.awaitRestored()

        assertIs<PlayerStatusRestoreState.Restored>(restored)
        assertEquals(1, loads)
        assertEquals("123", player.currentMedia.value?.id)
        assertEquals("123", player.queueSnapshot.value.currentMedia?.id)
        assertEquals(
            listOf("redefinencm://playbackPlaceHolder?id=123", "redefinencm://playbackPlaceHolder?id=qq:track-mid"),
            player.queueSnapshot.value.items.map { it.placeholderUri },
        )
        assertEquals(4_321, player.position.value)
        assertFalse(player.isPlaying.value)
    }
}
