package com.leejlredstar.redefinencm.kmp

import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import androidx.test.platform.app.InstrumentationRegistry
import com.leejlredstar.redefinencm.kmp.player.ExoPlayerPlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestorer
import com.leejlredstar.redefinencm.kmp.transition.BeatAcceleratorState
import com.leejlredstar.redefinencm.kmp.transition.BeatGridSource
import com.leejlredstar.redefinencm.kmp.transition.InferenceAccelerator
import com.leejlredstar.redefinencm.kmp.transition.SmartPlaylistService
import com.leejlredstar.redefinencm.kmp.transition.TrackAnalyzer
import com.leejlredstar.redefinencm.kmp.transition.SongTransitionCoordinator
import com.leejlredstar.redefinencm.kmp.transition.SongTransitionMode
import com.leejlredstar.redefinencm.kmp.transition.TransitionKind
import com.leejlredstar.redefinencm.kmp.transition.TransitionPlan
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.mp.KoinPlatform
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/** Real queue, coordinator, ExoPlayers and Android media clock. Run on an empty debug AVD. */
@RunWith(AndroidJUnit4::class)
class SmartTransitionPlaybackTest {
    @Test
    fun smartModeHandsOverTwiceWithoutAnalysisOrUserIntervention() = runBlocking {
        assumeTrue("Use a disposable emulator", Build.HARDWARE in listOf("ranchu", "goldfish"))
        val koin = KoinPlatform.getKoin()
        withTimeout(30_000) { koin.get<PlayerStatusRestorer>().awaitRestored() }
        val player = koin.get<PlatformPlayer>() as ExoPlayerPlatformPlayer
        assumeTrue("The emulator's debug queue must be empty", player.queueSnapshot.value.items.isEmpty())
        val coordinator = koin.get<SongTransitionCoordinator>()
        val previous = withTimeout(5_000) { coordinator.preferences.filterNotNull().first() }
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val audio = File.createTempFile("transition-", ".wav", directory)
        try {
            writeTone(audio)
            // Unknown provider on purpose: analysis cannot resolve these IDs, no account or
            // network participates, and SMART must actually play its equal-power fallback.
            val tracks = listOf("a", "b", "c").map { name ->
                MediaInfo("fixture:$name", name, "fixture", albumTitle = name,
                    duration = DurationMs, placeholderUri = Uri.fromFile(audio).toString())
            }
            withContext(Dispatchers.Main) {
                coordinator.setMode(SongTransitionMode.SMART)
                player.restoreQueue(tracks, 0, 18_000, shuffle = false)
                withTimeout(10_000) { coordinator.lastPlan.first { it?.plan?.incomingMediaId == tracks[1].id } }
                val initialOccurrence = player.playbackOccurrence.value
                val firstDeck = player.sessionPlayer.value
                var lastDeck = firstDeck
                var swaps = 0
                val overlaps = linkedSetOf<Pair<String, String>>()
                player.play()
                withTimeout(65_000) {
                    do {
                        delay(50)
                        val deck = player.sessionPlayer.value
                        if (deck !== lastDeck) {
                            swaps++
                            lastDeck = deck
                            Log.i(Tag, "Active deck swapped to ${player.currentMedia.value?.id} at ${deck.currentPosition}ms")
                        }
                        val blend = player.transitionBlend.value
                        if (blend != null && blend.progress in 0.25f..0.75f) {
                            val pair = blend.outgoing.id to blend.incoming.id
                            if (overlaps.add(pair)) {
                                Log.i(Tag, "Overlap $pair ${blend.plan.kind}, ${blend.elapsedMs}/${blend.plan.overlapMs}ms")
                                assertEquals(TransitionKind.CROSSFADE, blend.plan.kind)
                                assertTrue("Audible deck must be partway through its gain curve", deck.volume > 0f && deck.volume < player.volume.value)
                                coordinator.assertObserved(TransitionKind.CROSSFADE)
                            }
                        }
                    } while (player.currentIndex.value != 2 || player.transitionBlend.value != null)
                }
                assertEquals("Natural queue advances are not overlaps", listOf(tracks[0].id to tracks[1].id, tracks[1].id to tracks[2].id), overlaps.toList())
                assertEquals(2, swaps)
                assertTrue(firstDeck === player.sessionPlayer.value)
                assertEquals(initialOccurrence + 2, player.playbackOccurrence.value)
            }
        } finally {
            withContext(Dispatchers.Main) {
                player.pause()
                player.clearQueue()
                coordinator.setMode(previous.mode)
            }
            audio.delete()
        }
        Unit
    }

    /** Opt-in: staged synthetic MP3s and the pinned model, never the user's library or the network. */
    @Test
    @SdkSuppress(minSdkVersion = 29)
    fun analyzesLocalDownloadsAndExecutesTheResultingPlan() = runBlocking {
        assumeTrue("Use a disposable emulator", Build.HARDWARE in listOf("ranchu", "goldfish"))
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("See the smart-transition QA instructions", args.getString("automixLocal") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val koin = KoinPlatform.getKoin()
        withTimeout(30_000) { koin.get<PlayerStatusRestorer>().awaitRestored() }
        val player = koin.get<PlatformPlayer>() as ExoPlayerPlatformPlayer
        assumeTrue("The emulator's debug queue must be empty", player.queueSnapshot.value.items.isEmpty())
        val coordinator = koin.get<SongTransitionCoordinator>()
        val analyzer = koin.get<TrackAnalyzer>()
        val previous = withTimeout(5_000) { coordinator.preferences.filterNotNull().first() }
        val resolver = context.contentResolver
        val rows = mutableListOf<Uri>()
        val shortWav = File.createTempFile("short-transition-", ".wav", context.cacheDir)
        try {
            check(File(context.noBackupFilesDir, "automix/beat_this_small0_t750.tflite").isFile) { "Stage the pinned LiteRT model first" }
            val baseId = System.currentTimeMillis() * 10
            val tracks = listOf(120, 122).mapIndexed { index, bpm ->
                val id = baseId + index
                val mp3 = File(context.cacheDir, "automix-$bpm.mp3")
                val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, "$id.mp3")
                    put(MediaStore.MediaColumns.MIME_TYPE, "audio/mpeg")
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/RedefineNCM/")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
                rows.add(uri)
                checkNotNull(resolver.openOutputStream(uri)).use { output -> mp3.inputStream().use { it.copyTo(output) } }
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                MediaInfo("$id", "$bpm BPM", "fixture", albumTitle = "Fixture $bpm",
                    placeholderUri = "redefinencm://playbackPlaceHolder?id=$id", duration = 192L * 60_000 / bpm + 600)
            }
            // Exercise the actual app's local resolver, MediaCodec decoder, model loader, feature
            // extraction and beat fitter before arming. No fake GPU/model or supplied beat grid.
            val (outgoing, incoming) = withTimeout(240_000) { tracks.map { checkNotNull(analyzer.analyze(it)) } }
            val tail = checkNotNull(outgoing.tail)
            val head = checkNotNull(incoming.head)
            val device = coordinator.accelerator.value
            Log.i(Tag, "Model=$device tailBpm=${tail.grid?.bpm} headBpm=${head.grid?.bpm}")
            val windows = "tail=${tail.startMs}..${tail.endMs}ms peak=${tail.energy.peakDb}dB, head=${head.startMs}..${head.endMs}ms peak=${head.energy.peakDb}dB"
            Log.i(Tag, windows)
            assertTrue("The local tail must reach playback's end: $windows", kotlin.math.abs(tail.endMs - tracks.first().duration) < 1_000)
            assertTrue("Both windows must include the fixture's music: $windows",
                head.endMs >= 44_000 && tail.energy.lastAudibleEndMs() != null && head.energy.firstAudibleMs() != null)
            val tailGrid = checkNotNull(tail.grid) { "The 120 BPM fixture must have a measured tail grid: $device" }
            val headGrid = checkNotNull(head.grid) { "The 122 BPM fixture must have a measured head grid: $device" }
            assertEquals(120.0, tailGrid.bpm, 1.0)
            assertEquals(122.0, headGrid.bpm, 1.0)
            assertTrue("Both fixture grids must be confident enough for beat matching: $tailGrid, $headGrid",
                listOf(tailGrid, headGrid).all { it.confidence >= 0.5 && it.downbeatConfidence >= 0.4 })
            val sources = listOf(tail.gridSource, head.gridSource)
            val accelerators = listOf(outgoing.beatAccelerator, incoming.beatAccelerator)
            Log.i(Tag, "Measured grid sources=$sources neural accelerators=$accelerators")
            when (device) {
                is BeatAcceleratorState.Ready -> {
                    assertEquals(listOf(BeatGridSource.MODEL, BeatGridSource.MODEL), sources)
                    assertEquals(listOf(device.accelerator, device.accelerator), accelerators)
                }
                is BeatAcceleratorState.Unavailable -> {
                    assertEquals(listOf(BeatGridSource.LOCAL_RHYTHM, BeatGridSource.LOCAL_RHYTHM), sources)
                    assertTrue("Local rhythm is not accelerated inference", accelerators.all { it == null })
                }
                else -> error("No accelerator decision after analysis: $device")
            }
            if (args.getString("automixRequireAccelerator") == "true") {
                assertTrue("This run requires GPU inference on both real sections, not a probe or DSP: $device, $sources",
                    device is BeatAcceleratorState.Ready && device.accelerator == InferenceAccelerator.GPU &&
                        sources.all { it == BeatGridSource.MODEL } && accelerators.all { it == InferenceAccelerator.GPU })
            }

            // No third staged MP3 or external provider. The short WAV can play but cannot form a
            // mix. The production service should move it after the measured 120→122 BPM pair.
            val shortDurationMs = 8_000L
            writeTone(shortWav, shortDurationMs)
            val short = MediaInfo("fixture:short-$baseId", "short", "fixture", duration = shortDurationMs, placeholderUri = Uri.fromFile(shortWav).toString())
            val input = listOf(tracks[0], short, tracks[1])
            assertTrue("Both measured tracks must have both ends before requesting an offline preview",
                listOf(outgoing, incoming).all { it.head?.grid != null && it.tail?.grid != null })
            val preview = withTimeout(30_000) { koin.get<SmartPlaylistService>().prepare(input) }
            val expectedOrder = listOf(tracks[0], tracks[1], short)
            assertEquals(listOf(0, 2, 1), preview.order.occurrenceIndices)
            assertEquals(expectedOrder, preview.tracks)
            assertEquals(2, preview.analyzedCount)
            assertEquals(0, preview.order.originalConfirmedPairs)
            assertEquals(1, preview.order.confirmedPairs)
            assertEquals(0, preview.order.estimatedPairs)
            assertEquals(2, preview.order.totalPairs)
            assertTrue("Preview cannot start or replace playback", player.queueSnapshot.value.items.isEmpty())
            withContext(Dispatchers.Main) {
                coordinator.setMode(SongTransitionMode.SMART)
                player.setShuffleEnabled(false)
                player.setQueue(preview.tracks)
                val firstDeck = player.sessionPlayer.value
                val initialOccurrence = player.playbackOccurrence.value
                assertEquals(expectedOrder, player.queueSnapshot.value.items)
                assertEquals(0, player.currentIndex.value)
                withTimeout(10_000) { while (firstDeck.playbackState != androidx.media3.common.Player.STATE_READY) delay(50) }
                val plan = withTimeout(10_000) { coordinator.lastPlan.filterNotNull().first {
                    it.plan?.let { p -> p.outgoingMediaId == tracks[0].id && p.incomingMediaId == tracks[1].id && p.kind == TransitionKind.BEAT_MATCHED } == true
                }.plan!! }
                assertEquals(headGrid.bpm / tailGrid.bpm, plan.outgoingRate, 0.00001)
                assertTrue("These fixtures require a tempo ramp", plan.changesTempo && plan.outgoingRate > 1.0)
                player.seekTo((plan.rampStartMs - plan.incomingEntryMs - 12_000).coerceAtLeast(0L))
                var rampRate = 1f
                val overlap = withTimeout(55_000) {
                    while (firstDeck.currentPosition < plan.startMs && player.sessionPlayer.value === firstDeck) {
                        rampRate = maxOf(rampRate, firstDeck.playbackParameters.speed)
                        delay(25)
                    }
                    player.transitionBlend.filterNotNull().first { it.progress in 0.55f..0.75f }
                }
                assertTrue("Sampled outgoing ramp must approach ${plan.outgoingRate}x, not stay at 1x: $rampRate",
                    rampRate > 1f && kotlin.math.abs(rampRate - plan.outgoingRate) < 0.005)
                assertEquals("The executed timings must be the analyzed plan, not just the same kind", plan, overlap.plan)
                assertEquals(tracks[0].id, overlap.outgoing.id)
                assertEquals(tracks[1].id, overlap.incoming.id)
                coordinator.assertObserved(TransitionKind.BEAT_MATCHED)
                val secondDeck = player.sessionPlayer.value
                assertTrue("The analyzed plan must switch decks", firstDeck !== secondDeck)
                assertTrue("Both actual decks must still be sounding in the overlap", listOf(firstDeck, secondDeck).all {
                    it.isPlaying && it.volume > 0f && it.volume < player.volume.value
                })
                assertEquals(1f, secondDeck.playbackParameters.speed, 0.0001f)
                assertEquals(1, player.currentIndex.value)
                assertEquals(initialOccurrence + 1, player.playbackOccurrence.value)
                withTimeout(25_000) { player.transitionBlend.first { it == null } }
                assertEquals(0, firstDeck.mediaItemCount)
                assertTrue(secondDeck === player.sessionPlayer.value && secondDeck.isPlaying)
                // Seek only within B, never select the final slot. Natural advance, without a
                // second mix, must finish the complete arranged sequence on the same player.
                assertTrue(secondDeck.duration > 5_000)
                player.seekTo(secondDeck.duration - 2_000)
                withTimeout(12_000) { while (player.currentIndex.value != 2 || !secondDeck.isPlaying) delay(25) }
                assertEquals(short.id, secondDeck.currentMediaItem?.mediaId)
                assertTrue(secondDeck === player.sessionPlayer.value)
                assertEquals(initialOccurrence + 2, player.playbackOccurrence.value)
                assertEquals(expectedOrder, player.queueSnapshot.value.items)
                coordinator.assertObserved(TransitionKind.BEAT_MATCHED)
                Log.i(Tag, "Analyzed $sources, ${tailGrid.bpm}→${headGrid.bpm} BPM: executed $plan, ramp=$rampRate, arranged indices=${preview.order.occurrenceIndices}")
            }
        } finally {
            withContext(Dispatchers.Main) {
                player.pause()
                player.clearQueue()
                coordinator.setMode(previous.mode)
            }
            rows.forEach { resolver.delete(it, null, null) }
            shortWav.delete()
        }
        Unit
    }

    /** Controlled plan: verifies tempo execution on two ExoPlayers, NOT beat detection or model inference. */
    @Test
    fun executesASuppliedTempoMatchedPlanOnRealDecks() = runBlocking {
        assumeTrue("Use a disposable emulator", Build.HARDWARE in listOf("ranchu", "goldfish"))
        val koin = KoinPlatform.getKoin()
        withTimeout(30_000) { koin.get<PlayerStatusRestorer>().awaitRestored() }
        val player = koin.get<PlatformPlayer>() as ExoPlayerPlatformPlayer
        assumeTrue("The emulator's debug queue must be empty", player.queueSnapshot.value.items.isEmpty())
        val coordinator = koin.get<SongTransitionCoordinator>()
        val previous = withTimeout(5_000) { coordinator.preferences.filterNotNull().first() }
        val directory = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
        val audio = File.createTempFile("tempo-plan-", ".wav", directory)
        try {
            writeTone(audio)
            val tracks = listOf("out", "in").map { name ->
                MediaInfo("fixture:tempo-$name", name, "fixture", duration = DurationMs, placeholderUri = Uri.fromFile(audio).toString())
            }
            val plan = TransitionPlan(
                tracks[0].id, tracks[1].id, TransitionKind.BEAT_MATCHED,
                rampStartMs = 21_000, startMs = 25_000, incomingEntryMs = 125,
                overlapMs = 6_000, outgoingRate = 1.02, swapAfterMs = 3_000,
            )
            withContext(Dispatchers.Main) {
                coordinator.setMode(SongTransitionMode.CROSSFADE) // No analyzer or model in this scenario.
                player.restoreQueue(tracks, 0, 18_000, shuffle = false)
                val outgoing = player.sessionPlayer.value
                withTimeout(10_000) {
                    coordinator.lastPlan.filterNotNull().first { result ->
                        result.plan?.let { it.kind == TransitionKind.CROSSFADE && it.incomingMediaId == tracks[1].id } == true
                    }
                    while (outgoing.playbackState != androidx.media3.common.Player.STATE_READY || outgoing.duration != DurationMs) delay(50)
                }
                assertEquals(1f, outgoing.playbackParameters.speed, 0.0001f)
                val initialOccurrence = player.playbackOccurrence.value
                player.armTransition(plan)
                player.play()
                // Sample the real outgoing deck during its ramp, not the rate in the supplied plan.
                val rampRate = withTimeout(12_000) {
                    while (outgoing.currentPosition < plan.rampStartMs || outgoing.playbackParameters.speed <= 1.005f) delay(25)
                    outgoing.playbackParameters.speed
                }
                assertTrue(outgoing.currentPosition < plan.startMs && player.sessionPlayer.value === outgoing)
                val overlap = withTimeout(12_000) { player.transitionBlend.filterNotNull().first { it.progress in 0.55f..0.75f } }
                assertEquals(plan, overlap.plan)
                assertEquals(tracks[0].id, overlap.outgoing.id)
                assertEquals(tracks[1].id, overlap.incoming.id)
                coordinator.assertObserved(TransitionKind.BEAT_MATCHED)
                val incoming = player.sessionPlayer.value
                assertTrue("The session must now wrap the other ExoPlayer", incoming !== outgoing)
                assertTrue(outgoing.isPlaying && incoming.isPlaying)
                assertTrue("Both actual decks must have intermediate gains", listOf(outgoing, incoming).all { it.volume > 0f && it.volume < player.volume.value })
                assertEquals(1f, incoming.playbackParameters.speed, 0.0001f)
                withTimeout(8_000) { player.transitionBlend.first { it == null } }
                assertTrue(player.sessionPlayer.value === incoming && incoming.isPlaying)
                assertEquals(0, outgoing.mediaItemCount)
                assertEquals(1f, incoming.playbackParameters.speed, 0.0001f)
                assertEquals(1, player.currentIndex.value)
                assertEquals(tracks[1].id, incoming.currentMediaItem?.mediaId)
                assertEquals(initialOccurrence + 1, player.playbackOccurrence.value)
                Log.i(Tag, "Executed controlled BEAT_MATCHED plan (no inference): rampRate=$rampRate overlap=${overlap.elapsedMs}ms incomingRate=${incoming.playbackParameters.speed}")
            }
        } finally {
            withContext(Dispatchers.Main) {
                player.pause()
                player.clearQueue()
                coordinator.setMode(previous.mode)
            }
            audio.delete()
        }
        Unit
    }

    /** Sticky, deduplicated diagnostic kind; never use it instead of the current pair's actual blend and deck swap. */
    private suspend fun SongTransitionCoordinator.assertObserved(expected: TransitionKind) {
        withTimeout(2_000) { lastObservedOverlap.first { it == expected } }
    }

    private fun writeTone(file: File, durationMs: Long = DurationMs) {
        val rate = 8_000
        val count = rate * durationMs.toInt() / 1000
        val bytes = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(count * 2)
        repeat(count) { bytes.putShort((3_000 * sin(2 * PI * 220 * it / rate)).toInt().toShort()) }
        file.writeBytes(bytes.array())
    }

    private companion object {
        const val DurationMs = 32_000L
        const val Tag = "SmartTransitionTest"
    }
}
