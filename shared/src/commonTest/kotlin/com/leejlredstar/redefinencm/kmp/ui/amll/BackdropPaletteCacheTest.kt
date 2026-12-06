package com.leejlredstar.redefinencm.kmp.ui.amll

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class BackdropPaletteCacheTest {
    private val blue = amllArtworkPalette(listOf(0xff2266bb.toInt()))
    private val red = amllArtworkPalette(listOf(0xffbc402b.toInt()))

    @Test
    fun failedLocalArtworkUsesRemoteButRetriesThePrimaryOnReselection() = runTest {
        val cache = BackdropPaletteCache()
        val first = AmllArtworkSelection(1L)
        val local = amllArtworkKey("content://fixture/123.cover.png", first)
        val remote = amllArtworkKey("https://example.test/123.jpg", first)
        val requests = mutableListOf<AmllArtworkKey>()
        assertEquals(blue, cache.load(listOf(local, remote)) {
            requests += it
            if (it == local) error("unreadable sidecar") else blue
        })
        assertNull(cache.peek(local))
        assertEquals(blue, cache.peek(remote))
        val next = AmllArtworkSelection(2L)
        val retried = amllArtworkKey(local.uri, next)
        assertEquals(red, cache.load(listOf(retried, amllArtworkKey(remote.uri, next))) {
            requests += it
            red
        })
        assertEquals(listOf(local, remote, retried), requests)
    }

    @Test
    fun sameLocalUriIsReadAgainAfterReplacementOrReselection() = runTest {
        val cache = BackdropPaletteCache()
        val first = amllArtworkKey("file:/fixture/123.cover.png", AmllArtworkSelection(1L, 1L))
        val replacement = amllArtworkKey(first.uri, AmllArtworkSelection(1L, 2L))
        val next = amllArtworkKey(first.uri, AmllArtworkSelection(2L, 1L))
        assertEquals(blue, cache.load(listOf(first)) { blue })
        assertEquals(blue, cache.load(listOf(first)) { error("same selection should use cache") })
        assertNull(cache.peek(replacement))
        assertEquals(red, cache.load(listOf(replacement)) { red })
        assertNull(cache.peek(next))
        assertEquals(red, cache.load(listOf(next)) { red })
        val unversioned = amllArtworkKey(first.uri, null)
        assertEquals(red, cache.load(listOf(unversioned)) { red })
        assertNull(cache.peek(unversioned))
    }

    @Test
    fun lateExtractionForAnAbandonedCoverDoesNotFillTheCache() = runTest {
        val cache = BackdropPaletteCache()
        val old = amllArtworkKey("https://example.test/old.jpg", AmllArtworkSelection(1L))
        val current = amllArtworkKey("https://example.test/current.jpg", AmllArtworkSelection(2L))
        val late = CompletableDeferred<AmllArtworkPalette>()
        val job = launch {
            cache.load(listOf(old)) { withContext(NonCancellable) { late.await() } }
            error("Cancelled extraction returned a palette")
        }
        try {
            runCurrent()
            job.cancel()
            assertEquals(red, cache.load(listOf(current)) { red })
        } finally {
            late.complete(blue)
            job.cancelAndJoin()
        }
        assertNull(cache.peek(old))
        assertEquals(red, cache.peek(current))
    }
}
