package com.leejlredstar.redefinencm.kmp.viewmodel

import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DynamicCoverUiStateTest {
    private val a = MediaInfo("123", "A", "Fixture", artworkUri = "https://example.test/a.jpg")
    private val b = MediaInfo("456", "B", "Fixture", artworkUri = "https://example.test/b.jpg")

    @Test
    fun exposesVideoOnlyToItsOwningSelection() {
        val url = "https://example.test/a.mp4"
        val artwork = LocalArtworkResolutionState(a, 1L, revision = 1L)
        val state = DynamicCoverUiState(artwork, url)
        assertEquals(url, state.urlFor(a, 1L, artwork))
        assertNull(state.urlFor(b, 1L, artwork))
        assertNull(state.urlFor(a, 3L, artwork.copy(occurrence = 3L)))
        assertNull(state.urlFor(a, 1L, artwork.copy(revision = 2L)))
        assertNull(state.urlFor(a.copy(artworkUri = b.artworkUri), 1L, artwork))
        assertNull(state.urlFor(null, 1L, artwork))
    }

    @Test
    fun videoWaitsForTheMatchingLocalArtworkDecision() {
        val pending = LocalArtworkResolutionState(a, 1L, pending = true)
        val completed = completeLocalArtworkResolutionState(pending, pending, localUri = null)
        val local = completed.copy(localUri = "content://fixture/a")
        assertFalse(localArtworkAllowsDynamicCover(a, pending, 1L))
        assertFalse(localArtworkAllowsDynamicCover(a, local, 1L))
        assertFalse(localArtworkAllowsDynamicCover(b, completed, 1L))
        assertFalse(localArtworkAllowsDynamicCover(a, completed, 3L))
        assertFalse(localArtworkAllowsDynamicCover(null, completed, 1L))
        assertTrue(localArtworkAllowsDynamicCover(a, completed, 1L))
    }

    @Test
    fun lateLocalResolutionCannotReplaceNewSelectionOfTheSameSong() {
        val pending = LocalArtworkResolutionState(a, 3L, pending = true, revision = 2L)
        val uri = "blob:fixture-a"
        assertSame(pending, completeLocalArtworkResolutionState(pending, pending.copy(occurrence = 1L), uri))
        assertSame(pending, completeLocalArtworkResolutionState(pending, pending.copy(media = b), uri))
        assertSame(pending, completeLocalArtworkResolutionState(pending, pending.copy(revision = 1L), uri))
        val completed = completeLocalArtworkResolutionState(pending, pending, uri)
        assertEquals(uri, completed.localUriFor(a, 3L))
        assertNull(completed.localUriFor(a, 1L))
        assertNull(completed.localUriFor(b, 3L))
        assertFalse(completed.pending)
    }

    @Test
    fun localArtworkUriIsReleasedWhenSelectionIsCancelled() = runTest {
        val releases = mutableListOf<String>()
        val uri = "blob:fixture-a"
        val job = launch {
            withTemporaryLocalArtworkUri(StandardTestDispatcher(testScheduler), { uri }, { releases += it }) {
                assertEquals(uri, it)
                awaitCancellation()
            }
        }
        runCurrent()
        assertTrue(releases.isEmpty())
        job.cancelAndJoin()
        assertEquals(listOf(uri), releases)
    }

    @Test
    fun cancellationDuringDispatcherHandoffReleasesTheAlreadyResolvedUri() = runTest {
        val releases = mutableListOf<String>()
        val uri = "blob:fixture-a"
        // The resolver completes before the original dispatcher can publish the URI.
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            withTemporaryLocalArtworkUri(
                StandardTestDispatcher(testScheduler, name = "artwork worker"),
                resolve = {
                    currentCoroutineContext().job.cancel()
                    uri
                },
                release = { releases += it },
                use = { error("Cancelled selection must not publish") },
            )
        }
        runCurrent()
        job.join()
        assertEquals(listOf(uri), releases)
    }
}
