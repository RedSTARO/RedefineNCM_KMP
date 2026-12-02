package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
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
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalPreloadedFontFamily
import com.leejlredstar.redefinencm.kmp.ui.theme.LocalReducedMotion
import com.leejlredstar.redefinencm.kmp.ui.theme.RedefineNCMTheme
import kotlinx.coroutines.Dispatchers
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import java.io.File
import javax.imageio.ImageIO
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
            assertPrintedCovers(png, feed)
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
            assertPrintedCovers(png, feed)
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
            assertPrintedCovers(png, feed)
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
                    CompositionLocalProvider(LocalReducedMotion provides (fontScale > 1f)) {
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

    fun capture(name: String): File {
        settle()
        val file = HomeFeedFixtures.report.resolve("$name.png")
        file.parentFile.mkdirs()
        frame().use { image ->
            assertNotNull(image.encodeToData(EncodedImageFormat.PNG)).use { file.writeBytes(it.bytes) }
        }
        return file
    }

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
        val point = node.boundsInWindow.center
        scene.sendPointerEvent(PointerEventType.Press, point, type = PointerType.Touch, timeMillis = nanos / 1_000_000)
        frame().close()
        scene.sendPointerEvent(PointerEventType.Release, point, type = PointerType.Touch, timeMillis = nanos / 1_000_000)
        settle()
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

    private fun artwork(): Rect = nodes(merged = false).single {
        it.config.getOrNull(SemanticsProperties.TestTag) == "home-feature-artwork"
    }.boundsInRoot.also { assertFalse(it.isEmpty, "Zero-size feature artwork") }

    fun assertHeroLayout(title: String, vararg labels: String) {
        val heading = nodes(merged = false).single { it.hasLabel(title) && it.config.contains(SemanticsProperties.Heading) }
        val art = artwork()
        val copy = listOf(heading.boundsInRoot) + labels.map { action(it).boundsInRoot }
        for ((index, rect) in copy.withIndex()) {
            assertFalse(rect.isEmpty, "Zero-size feature text or action: $rect")
            assertFalse(rect.overlaps(art), "Feature text/action $rect overlaps artwork $art")
            copy.take(index).forEach { assertFalse(it.overlaps(rect), "Feature labels/actions overlap: $it, $rect") }
        }
    }

    fun assertPrintedCovers(file: File, feed: HomeFeedState) {
        val image = assertNotNull(ImageIO.read(file))
        fun inksIn(rect: Rect) = buildSet {
            for (y in rect.top.toInt() until rect.bottom.toInt() step 2) {
                for (x in rect.left.toInt() until rect.right.toInt() step 2) add(image.getRGB(x, y) and 0xFFFFFF)
            }
        }
        val inks = inksIn(artwork())
        assertTrue(inks.size > 8, "Blank sleeve in ${file.name}")
        val hasImage = feed.tracks.any { it.artworkUri.isNotBlank() }
        for (ink in listOf(HomeFeedFixtures.SKY, HomeFeedFixtures.WATER)) {
            assertEquals(hasImage, ink in inks, "Missing or stale cover ink ${ink.toString(16)} in ${file.name}")
        }
        if (hasImage) {
            val shelf = feed.playlists.first()
            val cover = ImageIO.read(File(shelf.cover))
            // This is a second, different Coil request. Do not accept a loaded hero above a shelf
            // that is still placeholders. Sample interior pixels of that original local print.
            val expected = listOf(cover.getRGB(50, 50), cover.getRGB(50, 175)).map { it and 0xFFFFFF }
            val shelfInks = inksIn(action(shelf.name).boundsInRoot)
            assertTrue(expected.all { it in shelfInks }, "Unpainted playlist cover '${shelf.name}' in ${file.name}")
        }
    }
}
