package com.leejlredstar.redefinencm.kmp.smtc

import com.leejlredstar.redefinencm.kmp.player.InMemoryPlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.player.PlayerState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import org.freedesktop.dbus.types.Variant

class MprisSemanticsTest {
    @Test
    fun stopRetainsTheTrackAtZeroButIsNotPause() {
        val player = InMemoryPlatformPlayer(tickerIntervalMs = 60_000)
        val service = MprisService(player, null, null)
        fun publish() = service.update(MprisState(
            queue = player.queueSnapshot.value,
            playback = MprisPlayback(player.positionDiscontinuity.value, player.playbackOccurrence.value, player.state.value),
            stoppedOccurrence = service.stoppedOccurrence.value,
        ))
        fun status() = service.Get<Variant<String>>(MPRIS_PLAYER_INTERFACE, "PlaybackStatus").value
        try {
            player.setQueue(listOf(MediaInfo("1", "Synthetic", "Artist", duration = 15000)))
            player.seekTo(11000)
            service.Pause()
            publish()
            assertEquals("Paused", status())
            service.Stop()
            publish()
            assertEquals("Stopped", status())
            assertEquals(0L, player.position.value)
            assertEquals("1", player.currentMedia.value?.id)
            service.Play()
            publish()
            assertEquals("Playing", status())
        } finally {
            player.release()
        }
    }

    @Test
    fun stalePlayingSnapshotCannotUndoStopButLocalResumeClearsIt() {
        val player = InMemoryPlatformPlayer(tickerIntervalMs = 60_000)
        val service = MprisService(player, null, null)
        fun snapshot() = MprisState(
            queue = player.queueSnapshot.value,
            playback = MprisPlayback(player.positionDiscontinuity.value, player.playbackOccurrence.value, player.state.value),
            stoppedOccurrence = service.stoppedOccurrence.value,
        )
        fun status() = service.Get<Variant<String>>(MPRIS_PLAYER_INTERFACE, "PlaybackStatus").value
        try {
            player.setQueue(listOf(MediaInfo("1", "Synthetic", "Artist", duration = 15_000)))
            player.play()
            val playing = snapshot()
            service.update(playing)
            service.Stop()
            // combine can see the new stop marker before its nested playback flow delivers PAUSED.
            service.update(playing.copy(stoppedOccurrence = service.stoppedOccurrence.value))
            service.update(snapshot())
            assertEquals("Stopped", status())
            assertEquals(0L, player.position.value)

            player.play() // The app resumed locally, without a D-Bus Play command.
            service.update(snapshot())
            assertEquals("Playing", status())
            player.pause()
            service.update(snapshot())
            assertEquals("Paused", status())
        } finally {
            player.release()
        }
    }

    @Test
    fun seekedIsOnlyForAnExplicitJumpWithinAnOccurrence() {
        val player = InMemoryPlatformPlayer(tickerIntervalMs = 60_000)
        try {
            val duplicate = MediaInfo("1", "Synthetic", "Artist")
            player.setQueue(listOf(duplicate, duplicate))
            val first = MprisState(queue = player.queueSnapshot.value, playback = MprisPlayback(0, 1, PlayerState.PLAYING))
            assertNull(mprisSeekedPosition(first, first, 100L))
            val seek = first.copy(playback = first.playback.copy(discontinuity = 1))
            assertEquals(5000L, mprisSeekedPosition(first, seek, 5000L))
            player.seekToNext()
            val next = seek.copy(queue = player.queueSnapshot.value, playback = seek.playback.copy(occurrence = 2))
            assertNotEquals(first.trackPath, next.trackPath)
            assertNull(mprisSeekedPosition(first, next, 2500L))
        } finally {
            player.release()
        }
    }
}
