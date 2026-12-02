package com.leejlredstar.redefinencm.kmp.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.onConsumedWindowInsetsChanged
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.HorizontalRuler
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.leejlredstar.redefinencm.kmp.i18n.UiText
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.i18n.text
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.player.PlatformPlayer
import com.leejlredstar.redefinencm.kmp.player.PlaybackSource
import com.leejlredstar.redefinencm.kmp.ui.adaptive.LocalCompactAppBar
import com.leejlredstar.redefinencm.kmp.ui.adaptive.browseHeader
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveArtwork
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressiveLoadingState
import com.leejlredstar.redefinencm.kmp.ui.component.ExpressivePage
import com.leejlredstar.redefinencm.kmp.ui.component.LocalExpressivePageGutter
import com.leejlredstar.redefinencm.kmp.ui.component.UtilityReflow
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import com.leejlredstar.redefinencm.kmp.viewmodel.MainViewModel
import org.koin.compose.koinInject

internal val DailySource: UiText = UiText { it.dailyPicks }
internal val SearchEntryMaxWidth = 720.dp

internal fun replaceQueueWithDailyRecommendations(player: PlatformPlayer, tracks: List<MediaInfo>) {
    if (tracks.isEmpty()) return
    PlaybackSource.set(DailySource)
    player.setQueue(tracks, 0)
}

internal data class HomePlaylist(val id: Long, val name: String, val cover: String = "", val plays: Long = 0L)

internal data class HomeFeedState(
    val signedOut: Boolean = false,
    val sessionExpired: Boolean = false,
    val accountLoading: Boolean = false,
    val songsLoading: Boolean = false,
    val playlistsLoading: Boolean = false,
    val accountError: String? = null,
    val songsError: String? = null,
    val playlistsError: String? = null,
    val songsFromCache: Boolean = false,
    val playlistsFromCache: Boolean = false,
    val avatarUrl: String? = null,
    val nickname: String? = null,
    val tracks: List<MediaInfo> = emptyList(),
    val playlists: List<HomePlaylist> = emptyList(),
    val currentId: String? = null,
    val playing: Boolean = false,
)

@Composable
fun HomeScreen(
    scaffoldPadding: PaddingValues,
    onOpenPlaylist: (Long) -> Unit,
    onOpenMy: () -> Unit,
    onOpenRecognition: () -> Unit,
    onOpenDailySongs: () -> Unit = {},
    onOpenSearch: () -> Unit = {},
    onOpenLogin: () -> Unit = {},
    viewModel: MainViewModel = koinInject(),
    player: PlatformPlayer = koinInject(),
    settings: PlatformSettings = koinInject(),
    searchEntryModifier: Modifier = Modifier,
) {
    val recommend by viewModel.recommendSongs.collectAsState()
    val resources by viewModel.recommendResource.collectAsState()
    val accountLoading by viewModel.accountLoading.collectAsState()
    val accountError by viewModel.accountLoadError.collectAsState()
    val resourceError by viewModel.recommendResourceLoadError.collectAsState()
    val songsError by viewModel.recommendSongsLoadError.collectAsState()
    val resourceFromCache by viewModel.recommendResourceFromCache.collectAsState()
    val songsFromCache by viewModel.recommendSongsFromCache.collectAsState()
    val userDetail by viewModel.userDetail.collectAsState()
    val uid by viewModel.uid.collectAsState()
    val sessionExpired by viewModel.sessionExpired.collectAsState()
    val currentMedia by player.currentMedia.collectAsState()
    val playing by player.isPlaying.collectAsState()
    val songs = recommend?.data?.dailySongs.orEmpty()
    val queue = remember(songs) { songs.map { it.toMediaInfo() } }
    val playlists = remember(resources) {
        resources?.recommend.orEmpty().map { HomePlaylist(it.id, it.name, it.picUrl, it.playcount) }
    }
    HomeFeedContent(
        state = HomeFeedState(
            signedOut = uid == 0L && !accountLoading && accountError == null,
            sessionExpired = sessionExpired, accountLoading = accountLoading,
            songsLoading = accountLoading && recommend == null, playlistsLoading = accountLoading && resources == null,
            accountError = accountError?.text, songsError = songsError?.text, playlistsError = resourceError?.text,
            songsFromCache = songsFromCache, playlistsFromCache = resourceFromCache,
            avatarUrl = userDetail?.profile?.avatarUrl, nickname = userDetail?.profile?.nickname,
            tracks = queue, playlists = playlists, currentId = currentMedia?.id, playing = playing,
        ),
        scaffoldPadding = scaffoldPadding, searchEntryModifier = searchEntryModifier,
        onOpenSearch = onOpenSearch, onOpenMy = onOpenMy, onOpenRecognition = onOpenRecognition,
        onOpenLogin = onOpenLogin, onOpenDailySongs = onOpenDailySongs, onOpenPlaylist = onOpenPlaylist,
        onPlayAll = { replaceQueueWithDailyRecommendations(player, queue) },
        onTrack = { index ->
            val wholeList = settings.getBoolean(SettingKeys.REPLACE_PLAYLIST, SettingKeys.REPLACE_PLAYLIST_DEFAULT)
            playFromList(player, queue, index, wholeList, source = DailySource)
        },
        onRetry = viewModel::retryAccountData,
    )
}

@Composable
internal fun HomeFeedContent(
    state: HomeFeedState,
    scaffoldPadding: PaddingValues = PaddingValues(),
    searchEntryModifier: Modifier = Modifier,
    onOpenSearch: () -> Unit,
    onOpenMy: () -> Unit,
    onOpenRecognition: () -> Unit,
    onOpenLogin: () -> Unit,
    onPlayAll: () -> Unit,
    onOpenDailySongs: () -> Unit,
    onTrack: (Int) -> Unit,
    onOpenPlaylist: (Long) -> Unit,
    onRetry: () -> Unit,
) {
    ExpressivePage(headerOwnsTopInsets = true) {
        val gutter = LocalExpressivePageGutter.current
        val compactHeight = LocalCompactAppBar.current
        val topInsets = WindowInsets.browseHeader
        val statusBars = WindowInsets.statusBars
        var consumedInsets by remember { mutableStateOf(WindowInsets(0, 0, 0, 0)) }
        val safeTop = topInsets.exclude(consumedInsets).asPaddingValues().calculateTopPadding()
        val statusTop = statusBars.exclude(consumedInsets).asPaddingValues().calculateTopPadding()
        val hasPicks = !state.signedOut && state.tracks.isNotEmpty()
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val measure = (maxWidth - gutter * 2) / LocalDensity.current.fontScale.coerceAtLeast(1f)
            val wide = measure >= 840.dp
            val short = compactHeight || maxHeight < 480.dp
            val sectionGap = if (short) 16.dp else if (wide) 32.dp else 24.dp
            LazyColumn(
                modifier = Modifier.fillMaxSize()
                    .onConsumedWindowInsetsChanged { consumedInsets = it }
                    .homeControlBoundary(safeTop)
                    .homeStatusFade(statusTop, MaterialTheme.colorScheme.surface),
                contentPadding = PaddingValues(
                    start = gutter, end = gutter, top = safeTop + if (short) 4.dp else 12.dp,
                    bottom = scaffoldPadding.calculateBottomPadding() + 24.dp,
                ),
            ) {
                item(key = "masthead") {
                    HomeMasthead(state, measure >= 600.dp, onOpenSearch, onOpenMy, searchEntryModifier)
                }
                item(key = "feature") {
                    HomeListeningFeature(
                        tracks = if (hasPicks) state.tracks else emptyList(),
                        fromCache = hasPicks && state.songsFromCache,
                        refreshing = state.accountLoading,
                        short = short,
                        onPrimary = if (hasPicks) onPlayAll else onOpenRecognition,
                        onBrowse = onOpenDailySongs,
                        modifier = Modifier.padding(top = if (short) 8.dp else 16.dp),
                    )
                }
                if (state.signedOut) {
                    item(key = "sign-in") {
                        HomeAccountInvite(state.sessionExpired, onOpenLogin, Modifier.padding(top = sectionGap))
                    }
                } else {
                    // If the shared account request failed, show only the shelves that actually
                    // have data, then one recovery action. Never replace a playable cache.
                    if (state.accountError == null || hasPicks || state.playlists.isNotEmpty()) {
                        item(key = "shelves") {
                            HomeShelves(state, sectionGap, onTrack, onOpenDailySongs, onOpenRecognition, onOpenPlaylist, onRetry)
                        }
                    }
                    if (state.accountError != null) item(key = "account-error") {
                        HomeNotice(
                            title = state.accountError, message = null, icon = AppIcons.ErrorOutline,
                            action = strings.retry, onClick = onRetry, error = true,
                            modifier = Modifier.padding(top = sectionGap),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeShelves(
    state: HomeFeedState, gap: Dp,
    onTrack: (Int) -> Unit, onBrowse: () -> Unit, onRecognition: () -> Unit,
    onOpenPlaylist: (Long) -> Unit, onRetry: () -> Unit,
) {
    val shelf: @Composable () -> Unit = {
        HomePlaylists(
            items = state.playlists, isLoading = state.playlistsLoading,
            isFromCache = state.playlistsFromCache, isRefreshing = state.accountLoading,
            errorMessage = state.playlistsError.takeIf { state.accountError == null },
            onRetry = onRetry, onOpenPlaylist = onOpenPlaylist,
        )
    }
    val tracks: @Composable () -> Unit = {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            val error = state.songsError.takeIf { state.accountError == null }
            when {
                state.tracks.isNotEmpty() -> {
                    HomeTrackList(state.tracks, state.currentId, state.playing, onTrack, onBrowse)
                    if (error != null) HomeRefreshFailure(error, onRetry)
                    HomeRecognitionLink(onRecognition)
                }
                error != null -> HomeNotice(strings.dailyPicksLoadFailed, error, AppIcons.ErrorOutline, strings.retry, onRetry, error = true)
                state.songsLoading -> ExpressiveLoadingState(strings.dailyPicksLoading, Modifier.homeControl())
                else -> HomeNotice(strings.dailyPicksEmpty, null, AppIcons.Album, strings.reload, onRetry)
            }
        }
    }
    val section = Modifier.padding(top = gap)
    when {
        state.accountError != null && state.playlists.isEmpty() -> Box(section) { tracks() }
        state.accountError != null && state.tracks.isEmpty() -> Box(section) { shelf() }
        // Preserve the same shelf (including its scroll position/dialog) across window resizes.
        else -> UtilityReflow(
            besideAt = 840.dp * LocalDensity.current.fontScale.coerceAtLeast(1f),
            leadingFraction = 0.61f, gap = gap, modifier = section, leading = shelf, detail = tracks,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun HomeMasthead(
    state: HomeFeedState, wide: Boolean, onSearch: () -> Unit, onProfile: () -> Unit, searchEntryModifier: Modifier,
) {
    Row(
        Modifier.fillMaxWidth().homeControl(),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        if (wide) {
            Text(
                strings.forYou, modifier = Modifier.weight(1f).semantics { heading() },
                style = MaterialTheme.typography.titleLargeEmphasized, color = MaterialTheme.colorScheme.onSurface,
            )
        }
        val searchWidth = if (wide) Modifier.widthIn(max = 360.dp).fillMaxWidth() else Modifier.weight(1f)
        Surface(
            onClick = onSearch, shape = CircleShape,
            color = MaterialTheme.colorScheme.surfaceContainerHigh, contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = searchWidth.then(searchEntryModifier).semantics { role = Role.Button },
        ) {
            // This geometry is shared with the flight to the actual Search editor.
            Row(
                Modifier.heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(AppIcons.Search, contentDescription = null)
                Text(SearchPlaceholder, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val profileLabel = state.nickname?.takeIf(String::isNotBlank)?.let(strings::openUserProfile) ?: strings.me
        Surface(
            onClick = onProfile, shape = CircleShape,
            modifier = Modifier.size(48.dp).semantics { role = Role.Button; contentDescription = profileLabel },
        ) {
            ExpressiveArtwork(
                model = state.avatarUrl, contentDescription = null, modifier = Modifier.fillMaxSize(), shape = CircleShape,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                contentColor = MaterialTheme.colorScheme.onSecondaryContainer, placeholderIcon = AppIcons.Person,
            )
        }
    }
}

// A ruler lets each foreground group find the inset in its own coordinates at placement time,
// including when a lazy item moves. The shape clips both drawing and hit testing; an opaque
// overlay on the list would hide art and leave invisible controls behind it.
private val HomeControlTop = HorizontalRuler()

private fun Modifier.homeControlBoundary(top: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height, rulers = { HomeControlTop provides top.toPx() }) {
        placeable.placeRelative(0, 0)
    }
}

internal fun Modifier.homeControl(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) {
        // Reading the ruler tracks the provider; also track this item's position so a LazyColumn
        // move (including moving a cached item back on screen) recomputes its local clip.
        val origin = coordinates?.localToRoot(Offset.Zero)
        val top = if (origin?.y?.isFinite() == true) {
            HomeControlTop.current(0f).coerceIn(0f, placeable.height.toFloat())
        } else 0f
        // Keep the child placed even when completely under the bar. Unplacing it can stop
        // Compose notifying it when the lazy item next moves, leaving a blank heading on return.
        placeable.placeRelativeWithLayer(0, 0) {
            clip = top > 0f
            shape = if (clip) HomeControlClip(top) else RectangleShape
            // An empty outline alone does not suppress drawing on every graphics backend.
            alpha = if (top >= size.height) 0f else 1f
        }
    }
}

private data class HomeControlClip(val top: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rectangle(Rect(0f, top.coerceAtMost(size.height), size.width, size.height))
}

/** Retain the root's icon contrast without painting a new, hard app-bar strip. */
private fun Modifier.homeStatusFade(statusTop: Dp, surface: Color): Modifier = drawWithCache {
    val barHeight = statusTop.toPx().coerceAtMost(size.height)
    val fadeEnd = (barHeight + 16.dp.toPx()).coerceAtMost(size.height)
    val fade = if (barHeight > 0f) {
        Brush.verticalGradient(
            0f to surface.copy(alpha = 0.92f),
            (barHeight / fadeEnd) to surface.copy(alpha = 0.82f),
            1f to surface.copy(alpha = 0f),
            endY = fadeEnd,
        )
    } else null
    onDrawWithContent {
        drawContent()
        if (fade != null) drawRect(fade, size = Size(size.width, fadeEnd))
    }
}
