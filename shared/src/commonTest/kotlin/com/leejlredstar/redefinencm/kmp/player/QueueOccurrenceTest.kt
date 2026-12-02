package com.leejlredstar.redefinencm.kmp.player

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class QueueOccurrenceTest {
    @Test
    fun aSourceOfferDoesNotFollowAnIdenticalSongIntoADifferentQueueSlotOrReplay() {
        val player = InMemoryPlatformPlayer(tickerIntervalMs = 60_000)
        try {
            val duplicate = MediaInfo("1", "Synthetic", "Artist")
            player.setQueue(listOf(duplicate, duplicate))
            val offer = assertNotNull(player.currentQueueOccurrence())
            assertTrue(offer.matches(player.queueSnapshot.value, player.playbackOccurrence.value))
            player.seekToNext()
            assertFalse(offer.matches(player.queueSnapshot.value, player.playbackOccurrence.value))
            player.seekToPrevious()
            assertFalse(offer.matches(player.queueSnapshot.value, player.playbackOccurrence.value))
        } finally {
            player.release()
        }
    }
}
