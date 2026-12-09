package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.Font
import androidx.compose.ui.unit.Density
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.request.CachePolicy
import coil3.serviceLoaderEnabled
import com.leejlredstar.redefinencm.kmp.i18n.I18n
import com.leejlredstar.redefinencm.kmp.i18n.LanguageSetting
import com.leejlredstar.redefinencm.kmp.i18n.compactCount
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalPreloadedFontFamily
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalReducedMotion
import com.leejlredstar.redefinencm.kmp.ui.theme.RedefineNCMTheme
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/** Real Home composition and hit testing; no window, dependency injection, repositories or player. */
class HomeFeedRenderTest {
    @Test
    fun wideLightEditionPaintsTheCoverAndDispatchesTheDisplayedTrackAndPlaylist() {
        val feed = HomeFeedFixtures.records
        withHome(feed, 1280, 850) {
            val png = capture("wide-light-records")
            assertHeroLayout(strings.dailyPicks, strings.playAll, strings.browseDailyPicks)
            assertPaintedCovers(png, feed)
            val playlist = action(feed.playlists.first().name)
            val track = action(feed.tracks[1].title)
            assertTrue(playlist.boundsInRoot.right <= track.boundsInRoot.left, "Wide: shelf and opening tracks must occupy distinct columns")
            assertEquals(strings.playing, track.config.getOrNull(SemanticsProperties.StateDescription))
            assertTrue(actions(feed.tracks.last().title).isEmpty(), "The opening set isn't a second full list")
            tap(SearchPlaceholder)
            tap(strings.openUserProfile(feed.nickname!!))
            tap(strings.playAll)
            tap(strings.browseDailyPicks)
            tap(feed.tracks[1].title)
            tap(feed.playlists.first().name)
            assertEquals(listOf("search", "profile", "play-all", "browse", "track:1", "playlist:601"), events)
        }
    }

    @Test
    fun compactDarkEditionReachesTheShelfDialogAndOpeningTracksByScrolling() {
        val feed = HomeFeedFixtures.records
        withHome(feed, 390, 800, dark = true) {
            val png = capture("compact-dark-records")
            assertHeroLayout(strings.dailyPicks, strings.playAll, strings.browseDailyPicks)
            assertPaintedCovers(png, feed)
            reach(feed.playlists.first().name)
            tap(strings.viewAllRecommendedPlaylists)
            assertTrue(nodes(merged = false).any { it.config.contains(SemanticsProperties.IsDialog) })
            // The last record isn't an initial compact shelf card. The dialog must route its id.
            reach(feed.playlists.last().name, inDialog = true)
            tap(feed.playlists.last().name, inDialog = true)
            assertFalse(nodes(merged = false).any { it.config.contains(SemanticsProperties.IsDialog) })
            reach(feed.tracks[2].title)
            capture("compact-dark-opening-tracks")
            tap(feed.tracks[2].title)
            assertEquals(listOf("playlist:605", "track:2"), events)
        }
    }

    @Test
    fun draggingTheGalleryWidensTheSameCoverBeforeItSnapsAndTapsItsId() {
        val feed = HomeFeedFixtures.records
        val first = feed.playlists[0]
        val next = feed.playlists[1]
        withHome(feed, 390, 800) {
            settle()
            reach(first.name)
            val rail = galleryBounds()
            val probe = GalleryCover(next)
            val before = probe.measure(imageFrame("00-before"), rail, playlistButton(next, 1))
            val focal = playlistButton(first, 0).boundsInWindow

            // Move by a fraction of the *actual* large card. Send every in-between contact;
            // a single jumped Move can spend the whole drag merely crossing touch slop.
            val held = linkedMapOf<String, PaintedCover>()
            dragGallery(rail, focal.width * 0.85f) { step ->
                if (step % 2 == 0) {
                    val name = "${(step / 2).twoDigits()}-" + if (step == 10) "mid" else "drag"
                    val image = imageFrame(name)
                    if (step >= 4) held[name] = probe.measure(image, rail, playlistButton(next, 1))
                } else advance()
            }
            // Capture real release/snap frames as well, rather than jumping straight to idle.
            for ((index, frames) in listOf(1, 2, 3, 5, 8).withIndex()) {
                advance(frames - 1)
                imageFrame("${(9 + index).twoDigits()}-release")
            }
            settle()
            val after = probe.measure(imageFrame("14-after"), rail, playlistButton(next, 1))

            // Keep the measured evidence beside the PNGs so the triptych can quote actual widths.
            HomeFeedFixtures.report.resolve("gallery-motion/masks.csv").printWriter().use { out ->
                out.println("frame,playlist,ink_left_px,ink_width_px,hit_left_px,hit_width_px")
                for ((name, mask) in listOf("00-before" to before) + held.toList() + ("14-after" to after)) {
                    out.println("$name,${next.id},${mask.left},${mask.inkWidth},${mask.hit.left},${mask.hit.width}")
                }
            }
            val interior = held.values.filter { it.isInside(rail) }
            assertTrue(interior.size >= 2, "Need two post-slop frames clear of BOTH rail edges: $held, rail=$rail")
            val early = interior.first()
            val late = interior.last()
            // A fixed-width card sliding out from behind a viewport edge cannot pass this.
            assertTrue(late.inkWidth - early.inkWidth >= 16 && late.hit.width - early.hit.width >= 16f,
                "Same ${next.name} cover and button must widen together while held: $interior")
            assertTrue(after.inkWidth - before.inkWidth >= 24, "${next.name} didn't grow: $before -> $after")
            assertTrue(abs(after.hit.left - focal.left) <= 3f && abs(after.hit.width - focal.width) <= 3f,
                "Release didn't snap ${next.name} to the former focal slot: ${after.hit} vs $focal")
            assertTrue(abs(after.hit.left - held.values.last().hit.left) >= 4f, "Release didn't finish the partial drag")
            assertTrue(events.isEmpty(), "The drag activated a record: $events")
            tapAt(after.inkPoint)
            assertEquals(listOf("playlist:${next.id}"), events)
        }
    }

    @Test
    fun compactPeekAndItsNeighborOpenTheirOwnPlaylistsAtTheirFacingEdges() {
        val feed = HomeFeedFixtures.records
        withHome(feed, 390, 800) {
            settle()
            reach(feed.playlists.first().name)
            val rail = galleryBounds()
            val image = imageFrame()
            val (neighbor, spine) = feed.playlists.slice(1..2).mapIndexed { i, item ->
                GalleryCover(item).measure(image, rail, playlistButton(item, i + 1))
            }
            // At density 1 the 48–56dp small keyline is a real, separately actionable cover.
            assertTrue(spine.hit.width in 48f..56f && neighbor.hit.width > spine.hit.width,
                "Expected a narrow peek next to its wider neighbor: $neighbor, $spine")
            assertTrue(neighbor.hit.right <= spine.hit.left, "Named hit targets overlap: $neighbor, $spine")
            // Tap just INSIDE the facing painted/hit edges, rather than the much safer centers.
            tapAt(Offset(maxOf(spine.left.toFloat(), spine.hit.left) + 2f, spine.inkPoint.y))
            tapAt(Offset(minOf(neighbor.right + 1f, neighbor.hit.right) - 2f, neighbor.inkPoint.y))
            assertEquals(listOf("playlist:${feed.playlists[2].id}", "playlist:${feed.playlists[1].id}"), events)
        }
    }

    @Test
    fun reducedMotionScrollsEqualWidthCoversDirectlyWithTheSameSpokenActions() {
        val feed = HomeFeedFixtures.records
        val first = feed.playlists[0]
        val next = feed.playlists[1]
        withHome(feed, 390, 800, reducedMotion = true) {
            settle()
            reach(first.name)
            val rail = galleryBounds()
            val initial = imageFrame()
            val full = GalleryCover(first).measure(initial, rail, playlistButton(first, 0))
            val probe = GalleryCover(next)
            val held = mutableListOf<PaintedCover>()
            // Start on the first card so its press ripple doesn't tint the second card's
            // reference inks. The drag itself still moves the entire rack under a real finger.
            dragGallery(rail, full.hit.width * 0.85f, startX = full.hit.right - 4f) { step ->
                if (step in listOf(7, 11, 16)) {
                    held += probe.measure(imageFrame(), rail, playlistButton(next, 1))
                } else advance()
            }
            settle()
            val after = probe.measure(imageFrame(), rail, playlistButton(next, 1))
            assertTrue(held.all { it.isInside(rail) }, "Need the entire cover on screen, not a clipped edge: $held")
            assertTrue(held.first().hit.left - held.last().hit.left > 24f, "Equal width alone isn't scrolling: $held")
            for (sample in held + after) {
                assertTrue(abs(sample.inkWidth - full.inkWidth) <= 3 && abs(sample.hit.width - full.hit.width) <= 2f,
                    "Reduced motion changed a cover's width: $sample vs $full")
            }
            assertTrue(abs(after.hit.left - held.last().hit.left) <= 2f, "The paused finger release shouldn't snap")
            tapAt(after.inkPoint)
            assertEquals(listOf("playlist:${next.id}"), events)
        }
    }

    @Test
    fun desktopGalleryArrowsReachAndOpenTheLastRecordAndReturnToTheStart() {
        val feed = HomeFeedFixtures.records
        withHome(feed, 1280, 850) {
            settle()
            reach(feed.playlists.first().name)
            fun pageUntilEnd(direction: String) {
                var pages = 0
                while (!action(direction).config.contains(SemanticsProperties.Disabled)) {
                    assertTrue(pages++ < feed.playlists.size, "Paging '$direction' never reached the boundary")
                    tap(direction)
                }
                assertTrue(pages > 0, "Paging '$direction' was never enabled")
            }
            assertTrue(action(strings.carouselScrollBack).config.contains(SemanticsProperties.Disabled))
            pageUntilEnd(strings.carouselScrollForward)
            val last = feed.playlists.last()
            playlistButton(last, feed.playlists.lastIndex)
            tap(last.name)
            pageUntilEnd(strings.carouselScrollBack)
            tap(feed.playlists.first().name)
            assertEquals(listOf("playlist:${last.id}", "playlist:${feed.playlists.first().id}"), events)
        }
    }

    @Test
    fun oneLongUnillustratedPlaylistRemainsAnOpenableLargeTypeCardNotAPeek() {
        val records = HomeFeedFixtures.records
        val only = records.playlists.first().copy(name = "Letters from the coast · A slow afternoon on the last ferry home", cover = "", plays = 0)
        withHome(records.copy(playlists = listOf(only)), 320, 780, fontScale = 1.6f,
            reducedMotion = false, language = LanguageSetting.EN) {
            settle()
            reach(strings.viewAllRecommendedPlaylists)
            tap(strings.viewAllRecommendedPlaylists)
            reach(only.name, inDialog = true)
            tap(only.name, inDialog = true)
            reach(only.name)
            val record = action(only.name)
            assertTrue(record.boundsInWindow.width >= 200f, "A single playlist should not be a narrow peek")
            assertTrue(actions(strings.carouselScrollForward).isEmpty() && actions(strings.carouselScrollBack).isEmpty())
            val spoken = record.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().flatMap { it.lines() }
            assertTrue(only.name in spoken && strings.playlistPlays(compactCount(0L)) !in spoken)
            capture("compact-large-type-gallery-no-cover")
            tap(only.name)
            assertEquals(listOf("playlist:${only.id}", "playlist:${only.id}"), events)
        }
    }

    @Test
    fun guestCanSearchIdentifyAndSignInWithoutAnyPersonalizedData() {
        withHome(HomeFeedState(signedOut = true), 390, 800, language = LanguageSetting.EN) {
            capture("compact-light-guest-en")
            assertHeroLayout(strings.songRecognition, strings.recognitionIdentifySong)
            assertTrue(actions(strings.playAll).isEmpty())
            tap(SearchPlaceholder)
            tap(strings.me)
            tap(strings.recognitionIdentifySong)
            reach(strings.signIn)
            tap(strings.signIn)
            assertEquals(listOf("search", "profile", "recognition", "login"), events)
        }
    }

    @Test
    fun narrowLargeTypeKeepsTheDailyActionsReachableWithNoCover() {
        val records = HomeFeedFixtures.records
        val feed = records.copy(tracks = records.tracks.map { it.copy(artworkUri = "") })
        withHome(feed, 320, 780, dark = true, fontScale = 1.6f, language = LanguageSetting.EN) {
            val png = capture("narrow-dark-large-type-no-cover")
            assertHeroLayout(strings.dailyPicks, strings.playAll, strings.browseDailyPicks)
            assertPaintedCovers(png, feed)
            reach(strings.playAll)
            tap(strings.playAll)
            reach(strings.browseDailyPicks)
            tap(strings.browseDailyPicks)
            reach(feed.tracks.first().title)
            tap(feed.tracks.first().title)
            assertEquals(listOf("play-all", "browse", "track:0"), events)
        }
    }

    @Test
    fun shortJapaneseWindowReachesDailyActionsAndTheOpeningTrackList() {
        val feed = HomeFeedFixtures.records
        withHome(feed, 740, 360, language = LanguageSetting.JA) {
            capture("short-landscape-light-ja")
            assertHeroLayout(strings.dailyPicks, strings.playAll, strings.browseDailyPicks)
            tap(strings.playAll)
            tap(strings.browseDailyPicks)
            reach(strings.homeOpeningTracks)
            tap(strings.homeOpeningTracks)
            reach(feed.tracks.first().title)
            tap(feed.tracks.first().title)
            assertEquals(listOf("play-all", "browse", "browse", "track:0"), events)
        }
    }

    @Test
    fun cachedRecommendationsStayPlayableDuringRefreshAndAfterItFails() {
        val cached = HomeFeedFixtures.records.copy(songsFromCache = true, playlistsFromCache = true)
        val initial = cached.copy(accountLoading = true, songsLoading = true, playlistsLoading = true)
        withHome(initial, 360, 600) {
            settle()
            assertTrue(nodes(merged = false).any { it.hasLabel(strings.cachedDataUpdating) })
            // A screen reader dispatches the semantic action, not a synthetic mouse click.
            val activate = assertNotNull(action(strings.playAll).config.getOrNull(SemanticsActions.OnClick)?.action)
            assertTrue(activate())
            val message = "The refresh did not finish."
            show(cached.copy(playlistsError = message))
            assertTrue(nodes(merged = false).any { it.hasLabel(strings.showingCachedData) })
            // Keep the reason and retry secondary; don't replace playable cached content with
            // the empty-shelf failure panel.
            assertFalse(nodes(merged = false).any { it.hasLabel(strings.sectionLoadFailed(strings.recommendedPlaylists)) })
            tap(strings.playAll)
            reach(cached.playlists.first().name)
            tap(cached.playlists.first().name)
            reach(strings.retry)
            tap(strings.retry)
            reach(cached.tracks.first().title)
            tap(cached.tracks.first().title)
            assertEquals(listOf("play-all", "play-all", "playlist:601", "retry", "track:0"), events)
        }
    }

    @Test
    fun unavailableAccountOffersOneRetryAndRecognitionInsteadOfPlayback() {
        val message = "The listening library is temporarily unavailable."
        withHome(HomeFeedState(accountError = message), 960, 680, language = LanguageSetting.EN) {
            capture("wide-light-unavailable-en")
            assertTrue(actions(strings.playAll).isEmpty())
            tap(strings.recognitionIdentifySong)
            reach(strings.retry)
            assertEquals(1, actions(strings.retry).size)
            assertTrue(nodes(merged = false).any { it.hasLabel(message) })
            tap(strings.retry)
            assertEquals(listOf("recognition", "retry"), events)
        }
    }
}

private val homeFont by lazy {
    // Reuse the app's licensed variable font; CI need not have Chinese system fonts installed.
    val font = File("src/wasmJsMain/composeResources/font/noto_sans_sc_variable.ttf")
    check(font.isFile) { "Run from the :shared project directory: $font" }
    FontFamily(listOf(FontWeight.Normal, FontWeight.Medium, FontWeight.Bold).map { weight ->
        Font(font, weight, variationSettings = FontVariation.Settings(FontVariation.weight(weight.weight)))
    })
}

@OptIn(ExperimentalComposeUiApi::class, DelicateCoilApi::class)
private fun withHome(
    state: HomeFeedState,
    width: Int,
    height: Int,
    dark: Boolean = false,
    fontScale: Float = 1f,
    language: LanguageSetting = LanguageSetting.ZH,
    reducedMotion: Boolean = fontScale > 1f,
    verify: HomeScene.() -> Unit,
) {
    val previousLanguage = I18n.setting.value
    val previousLoader = SingletonImageLoader.get(PlatformContext.INSTANCE)
    // AsyncImage still fetches and decodes the PNG through Coil/Skia. Disable the HTTP plugin
    // and disk cache; this small fixture can decode on the scene thread as soon as it is sized.
    val loader = ImageLoader.Builder(PlatformContext.INSTANCE)
        .serviceLoaderEnabled(false).diskCache(null).networkCachePolicy(CachePolicy.DISABLED)
        .coroutineContext(Dispatchers.Unconfined).build()
    val events = mutableListOf<String>()
    val feed = mutableStateOf(state)
    try {
        I18n.apply(language)
        SingletonImageLoader.setUnsafe(loader)
        val scene = ImageComposeScene(width, height, density = Density(1f, fontScale)) {
            CompositionLocalProvider(LocalPreloadedFontFamily provides homeFont) {
                RedefineNCMTheme(darkTheme = dark) {
                    CompositionLocalProvider(LocalReducedMotion provides reducedMotion) {
                        HomeFeedContent(
                            state = feed.value,
                            onOpenSearch = { events += "search" }, onOpenMy = { events += "profile" },
                            onOpenRecognition = { events += "recognition" }, onOpenLogin = { events += "login" },
                            onPlayAll = { events += "play-all" }, onOpenDailySongs = { events += "browse" },
                            onTrack = { events += "track:$it" }, onOpenPlaylist = { events += "playlist:$it" },
                            onRetry = { events += "retry" },
                        )
                    }
                }
            }
        }
        try {
            HomeScene(scene, width, height, events) { feed.value = it }.verify()
        } finally {
            scene.close()
        }
    } finally {
        SingletonImageLoader.setUnsafe(previousLoader)
        loader.shutdown()
        I18n.apply(previousLanguage)
    }
}

private fun SemanticsNode.hasLabel(label: String): Boolean =
    config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label } ||
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { label in it.lines() }

@OptIn(ExperimentalComposeUiApi::class)
private class HomeScene(
    val scene: ImageComposeScene,
    val width: Int,
    val height: Int,
    val events: List<String>,
    private val setState: (HomeFeedState) -> Unit,
) {
    fun show(state: HomeFeedState) {
        setState(state)
        settle()
    }

    private var nanos = 0L
    private fun frame(): Image = scene.render(nanos.also { nanos += 16_666_667L })

    fun settle() {
        // Advance real Compose frames, including Material springs, instead of sleeping a fixed
        // time and hoping a frame was drawn. Every intermediate native snapshot is released.
        repeat(180) { i ->
            frame().close()
            if (i >= 2 && !scene.hasInvalidations()) return
        }
        fail("Home didn't settle after three seconds of frame time")
    }

    private fun framePng(): ByteArray = frame().use { image ->
        assertNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { it.bytes }
    }

    fun capture(name: String): File {
        settle()
        return HomeFeedFixtures.report.resolve("$name.png").apply { parentFile.mkdirs(); writeBytes(framePng()) }
    }

    /** Exactly one live frame. Settling here would discard the very motion being tested. */
    fun imageFrame(name: String? = null): BufferedImage {
        val png = framePng()
        if (name != null) HomeFeedFixtures.report.resolve("gallery-motion/$name.png").apply {
            parentFile.mkdirs()
            writeBytes(png)
        }
        return png.inputStream().use { assertNotNull(ImageIO.read(it)) }
    }

    fun advance(count: Int = 1) = repeat(count) { frame().close() }

    fun nodes(merged: Boolean): List<SemanticsNode> = scene.semanticsOwners.flatMap {
        it.getAllSemanticsNodes(mergingEnabled = merged)
    }

    private fun SemanticsNode.inDialog() = generateSequence(this) { it.parent }
        .any { it.config.contains(SemanticsProperties.IsDialog) }

    fun actions(label: String, inDialog: Boolean = false) = nodes(merged = true).filter {
        it.hasLabel(label) && it.config.contains(SemanticsActions.OnClick) && it.inDialog() == inDialog
    }

    fun action(label: String, inDialog: Boolean = false): SemanticsNode =
        assertNotNull(actions(label, inDialog).singleOrNull(), "Expected one accessible action: $label")

    private fun SemanticsNode.visible(): Boolean {
        val b = boundsInRoot
        return b.width > 0f && b.height > 0f && b.left >= 0f && b.right <= width && b.top >= 0f && b.bottom <= height &&
            b.height >= size.height - 1 && b.width >= size.width - 1
    }

    /** Use the hit area of the accessible action, not its callback: an obscured control fails. */
    fun tap(label: String, inDialog: Boolean = false) {
        val node = action(label, inDialog)
        assertTrue(node.visible(), "'$label' clipped: ${node.boundsInRoot} vs ${node.size}")
        assertFalse(node.config.contains(SemanticsProperties.Disabled), "'$label' disabled")
        // Dialogs have their own semantics root/layer. Send the hit in scene-window coordinates.
        tapAt(node.boundsInWindow.center)
    }

    private fun touch(type: PointerEventType, point: Offset) {
        assertTrue(point.x >= 0 && point.x < width && point.y >= 0 && point.y < height, "Touch off screen: $point")
        scene.sendPointerEvent(type, point, type = PointerType.Touch, timeMillis = nanos / 1_000_000)
    }

    fun tapAt(point: Offset) {
        touch(PointerEventType.Press, point)
        advance()
        touch(PointerEventType.Release, point)
        settle()
    }

    fun galleryBounds() = nodes(merged = false).single {
        it.config.getOrNull(SemanticsProperties.TestTag) == "home-playlist-gallery"
    }.boundsInWindow.also { assertFalse(it.isEmpty) }

    fun playlistButton(item: HomePlaylist, index: Int): SemanticsNode = action(item.name).also { node ->
        val config = node.config
        assertEquals(Role.Button, config.getOrNull(SemanticsProperties.Role), item.name)
        assertFalse(config.contains(SemanticsProperties.Disabled), item.name)
        val spoken = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().flatMap { it.lines() }
        assertTrue(item.name in spoken && strings.playlistPlays(compactCount(item.plays)) in spoken,
            "Full title and plays must survive the mask on one accessible button: $spoken")
        assertEquals(index, config.getOrNull(SemanticsProperties.CollectionItemInfo)?.columnIndex, item.name)
    }

    /** One finger stays on the rail. Hold still at the end to test the snap, not fling distance. */
    fun dragGallery(rail: Rect, distance: Float, startX: Float = rail.right - rail.width * 0.08f, onMove: (Int) -> Unit) {
        val start = Offset(startX, rail.top + rail.height * 0.46f)
        val end = start.copy(x = start.x - distance)
        assertTrue(rail.contains(start) && rail.contains(end), "Drag would leave gallery: $start -> $end vs $rail")
        touch(PointerEventType.Press, start)
        advance()
        for (step in 1..16) {
            val point = start.copy(x = start.x - distance * step / 16f)
            touch(PointerEventType.Move, point)
            onMove(step)
        }
        // Submit stationary samples through the same scene clock, leaving no launch velocity.
        repeat(8) { touch(PointerEventType.Move, end); advance() }
        touch(PointerEventType.Release, end)
    }

    /** Scroll the actual lazy viewport far enough to compose, place and fully reveal the target. */
    fun reach(label: String, inDialog: Boolean = false) {
        repeat(18) {
            if (actions(label, inDialog).any { it.visible() }) return
            val list = nodes(merged = false).singleOrNull {
                it.config.contains(SemanticsProperties.VerticalScrollAxisRange) && it.inDialog() == inDialog
            } ?: fail("No vertical viewport for '$label'")
            val scroll = assertNotNull(list.config.getOrNull(SemanticsActions.ScrollBy)?.action)
            assertTrue(scroll(0f, list.boundsInRoot.height * 0.36f), "Cannot scroll to '$label'")
            settle()
        }
        fail("'$label' was not reachable in ${width}x$height")
    }

    private fun artwork(): Rect? = nodes(merged = false).firstOrNull {
        it.config.getOrNull(SemanticsProperties.TestTag) == "home-feature-artwork"
    }?.boundsInRoot?.also { assertFalse(it.isEmpty, "Zero-size feature artwork") }

    fun assertHeroLayout(title: String, vararg labels: String) {
        val heading = nodes(merged = false).single { it.hasLabel(title) && it.config.contains(SemanticsProperties.Heading) }
        // The recognition edition has no cover; the copy then owns the whole feature.
        val art = artwork()
        val copy = listOf(heading.boundsInRoot) + labels.map { action(it).boundsInRoot }
        for ((index, rect) in copy.withIndex()) {
            assertFalse(rect.isEmpty, "Zero-size feature text or action: $rect")
            if (art != null) assertFalse(rect.overlaps(art), "Feature text/action $rect overlaps artwork $art")
            copy.take(index).forEach { assertFalse(it.overlaps(rect), "Feature labels/actions overlap: $it, $rect") }
        }
    }

    fun assertPaintedCovers(file: File, feed: HomeFeedState) {
        val image = assertNotNull(ImageIO.read(file))
        fun inksIn(rect: Rect) = buildSet {
            for (y in rect.top.toInt() until rect.bottom.toInt() step 2) {
                for (x in rect.left.toInt() until rect.right.toInt() step 2) add(image.getRGB(x, y) and 0xFFFFFF)
            }
        }
        val inks = inksIn(assertNotNull(artwork(), "No feature artwork in ${file.name}"))
        assertTrue(inks.size > 8, "Blank sleeve in ${file.name}")
        val hasImage = feed.tracks.any { it.artworkUri.isNotBlank() }
        for (ink in listOf(HomeFeedFixtures.SKY, HomeFeedFixtures.WATER)) {
            assertEquals(hasImage, ink in inks, "Missing or stale cover ink ${ink.toString(16)} in ${file.name}")
        }
        if (hasImage) {
            val shelf = feed.playlists.first()
            val cover = ImageIO.read(File(shelf.cover))
            // This is a second, different Coil request. Do not accept a loaded hero above a shelf
            // that is still placeholders. Sample the upper interior of that original local print:
            // the bottom of a gallery card carries the adaptive title scrim by design.
            val expected = listOf(cover.getRGB(50, 50), cover.getRGB(50, 120)).map { it and 0xFFFFFF }
            val shelfInks = inksIn(action(shelf.name).boundsInRoot)
            assertTrue(expected.all { it in shelfInks }, "Unpainted playlist cover '${shelf.name}' in ${file.name}")
        }
    }
}
