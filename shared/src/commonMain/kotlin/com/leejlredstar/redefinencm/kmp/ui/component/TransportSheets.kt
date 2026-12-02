package com.leejlredstar.redefinencm.kmp.ui.component

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.slideInHorizontally
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.dismiss
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.leejlredstar.redefinencm.kmp.AppNavigationRequests
import com.leejlredstar.amll.compose.rememberReducedMotionEnabled
import com.leejlredstar.redefinencm.kmp.data.api.dto.CommentMusicComments
import com.leejlredstar.redefinencm.kmp.getPlatform
import com.leejlredstar.redefinencm.kmp.i18n.strings
import com.leejlredstar.redefinencm.kmp.i18n.text
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestoreState
import com.leejlredstar.redefinencm.kmp.ui.icon.AppIcons
import com.leejlredstar.redefinencm.kmp.ui.theme.ContentAccentPalette
import com.leejlredstar.redefinencm.kmp.viewmodel.NowPlayingViewModel

/**
 * Which of the two transport sheets is open.
 *
 * Every surface that can reach the queue and the comments keeps one of these and draws
 * [TransportSheets] with it. A surface with its own pair of booleans and its own pair of
 * `if (show…) { …BottomSheet(…) }` blocks is one more copy to keep in step by hand.
 */
@Stable
internal class TransportSheetsState {
    private enum class Sheet { None, Queue, Comments }

    private var active by mutableStateOf(Sheet.None)
    val showQueue: Boolean get() = active == Sheet.Queue
    val showComments: Boolean get() = active == Sheet.Comments
    val anyOpen: Boolean get() = active != Sheet.None
    var commentsRequestedFor: String? = null

    fun openQueue() {
        active = Sheet.Queue
        commentsRequestedFor = null
    }

    fun openComments() {
        active = Sheet.Comments
        commentsRequestedFor = null
    }

    fun dismiss() {
        active = Sheet.None
        commentsRequestedFor = null
    }

    fun dismissIfUnavailable(available: Boolean) {
        if (!available) dismiss()
    }

    companion object {
        val Saver = listSaver<TransportSheetsState, String>(
            save = { listOf(it.active.name, it.commentsRequestedFor.orEmpty()) },
            restore = { saved ->
                TransportSheetsState().apply {
                    active = Sheet.valueOf(saved[0])
                    commentsRequestedFor = saved[1].takeIf(String::isNotEmpty)
                }
            },
        )
    }
}

@Composable
internal fun rememberTransportSheetsState(): TransportSheetsState =
    if (remember { getPlatform().isAndroid }) {
        rememberSaveable(saver = TransportSheetsState.Saver) { TransportSheetsState() }
    } else {
        remember { TransportSheetsState() }
    }

/**
 * The queue and comment sheets for a transport surface.
 *
 * Place at the end of the surface's root container so the sheets draw over it.
 *
 * @param onSeekClick runs in addition to the queue jump, for surfaces that also have to bring
 *   themselves back into view.
 */
@Composable
internal fun TransportSheets(
    state: TransportSheetsState,
    nowPlaying: NowPlayingUiState,
    accentPalette: ContentAccentPalette,
    viewModel: NowPlayingViewModel,
    onSeekClick: ((Int) -> Unit)? = null,
) {
    // Comments load when the sheet opens, and again when the track changes while it is open.
    // This effect runs here for every surface; surfaces do not run their own.
    val android = remember { getPlatform().isAndroid }
    val mediaId = nowPlaying.media?.id
    LaunchedEffect(state.showComments, mediaId) {
        if (!state.showComments || mediaId == null) return@LaunchedEffect
        // getComments refreshes page one and drops later pages. A restored sheet with data
        // for the same track is still the same visit, not a newly opened sheet.
        val hasCurrentResult = nowPlaying.hasLoadedComments || nowPlaying.commentsLoading ||
            nowPlaying.commentsLoadError != null
        if (!android || state.commentsRequestedFor != mediaId || !hasCurrentResult) {
            state.commentsRequestedFor = mediaId
            viewModel.getComments()
        }
    }
    val queueActions = rememberQueueActions(viewModel, onSeekClick)
    // On the desktop the queue and the comments slide in from the side, the way a window with
    // room to spare shows a panel; a drag-handled sheet rising from the bottom is a phone idiom.
    val sidePanels = remember { getPlatform().isDesktop }
    if (sidePanels) {
        if (!state.anyOpen) return
        val comments = rememberComments(nowPlaying, viewModel)
        TransportSidePanel(
            title = if (state.showQueue) strings.queue else strings.comments,
            onDismiss = state::dismiss,
        ) {
            if (state.showQueue) {
                QueuePanelContent(
                    playlist = nowPlaying.playList,
                    currentIndex = nowPlaying.currentIndex,
                    shuffleEnabled = nowPlaying.shuffleEnabled,
                    accentPalette = accentPalette,
                    actions = queueActions,
                    onSkipped = {},
                )
            } else {
                CommentPanelContent(
                    comments = comments.first,
                    hasLoadedData = nowPlaying.hasLoadedComments,
                    accentPalette = accentPalette,
                    paging = comments.second,
                    isLoading = nowPlaying.commentsLoading,
                    isFromCache = nowPlaying.commentsFromCache,
                    errorMessage = nowPlaying.commentsLoadError,
                    onRetry = viewModel::getComments,
                    totalCount = nowPlaying.comments?.total ?: 0L,
                    unsupported = nowPlaying.hasMedia && !nowPlaying.canComment,
                )
            }
        }
        return
    }
    if (android && state.anyOpen && !nowPlaying.hasMedia) {
        val restoreState by viewModel.playerStatusRestoreState.collectAsState()
        // Don't give the restored list an empty dataset long enough to clamp its saved offset.
        if (restoreState is PlayerStatusRestoreState.Loading) return
    }
    if (state.showQueue) {
        QueueBottomSheet(
            playlist = nowPlaying.playList,
            currentIndex = nowPlaying.currentIndex,
            shuffleEnabled = nowPlaying.shuffleEnabled,
            accentPalette = accentPalette,
            actions = queueActions,
            onDismiss = state::dismiss,
        )
    }
    if (state.showComments) {
        val comments = rememberComments(nowPlaying, viewModel)
        key(if (android) mediaId else Unit) {
            CommentBottomSheet(
                comments = comments.first,
                hasLoadedData = nowPlaying.hasLoadedComments,
                accentPalette = accentPalette,
                paging = comments.second,
                onDismiss = state::dismiss,
                isLoading = nowPlaying.commentsLoading,
                isFromCache = nowPlaying.commentsFromCache,
                errorMessage = nowPlaying.commentsLoadError,
                onRetry = viewModel::getComments,
                totalCount = nowPlaying.comments?.total ?: 0L,
                unsupported = nowPlaying.hasMedia && !nowPlaying.canComment,
            )
        }
    }
}

/** A focusable Compose dialog layer, with its content attached to the end edge. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun TransportSidePanel(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1 else -1
    val reducedMotion = rememberReducedMotionEnabled()
    val colors = MaterialTheme.colorScheme
    val slide = MaterialTheme.motionScheme.defaultSpatialSpec<IntOffset>()
    val closeLabel = strings.close
    Dialog(
        onDismissRequest = onDismiss,
        // This desktop sheet handles Escape on its own focus layer; don't also let Dialog
        // translate it into a second dismiss request through its platform back handler.
        properties = DialogProperties(dismissOnBackPress = false, usePlatformDefaultWidth = false),
    ) {
        val closeFocus = remember { FocusRequester() }
        val enter = remember { MutableTransitionState(false).apply { targetState = true } }
        BoxWithConstraints(Modifier.fillMaxSize().onPreviewKeyEvent { event ->
            // Consume both phases; dismiss on release so repeat cannot dismiss the next layer.
            if (event.key == Key.Escape) {
                if (event.type == KeyEventType.KeyUp) onDismiss()
                true
            // Search deliberately leaves this modal. Other window shortcuts must not leak through.
            } else if (event.key == Key.F && !event.isShiftPressed && (event.isCtrlPressed || event.isMetaPressed)) {
                if (event.type == KeyEventType.KeyDown) {
                    onDismiss()
                    AppNavigationRequests.openSearch()
                }
                true
            } else {
                false
            }
        }) {
            val panelWidth = minOf(maxWidth, SidePanelWidth)
            Box(Modifier.fillMaxSize().pointerInput(onDismiss) { detectTapGestures { onDismiss() } })
            AnimatedVisibility(
                visibleState = enter,
                enter = if (reducedMotion) EnterTransition.None else slideInHorizontally(slide) { it * direction },
                exit = ExitTransition.None,
                modifier = Modifier.align(Alignment.CenterEnd),
            ) {
                Surface(
                    color = colors.surfaceContainerLow,
                    contentColor = colors.onSurface,
                    shape = RoundedCornerShape(topStart = 16.dp, bottomStart = 16.dp),
                    modifier = Modifier.fillMaxHeight().width(panelWidth).semantics {
                        paneTitle = title
                        dismiss(label = closeLabel) {
                            onDismiss()
                            true
                        }
                    },
                ) {
                    Column(Modifier.fillMaxSize()) {
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.align(Alignment.End).padding(end = 16.dp).focusRequester(closeFocus),
                        ) {
                            Icon(AppIcons.Clear, contentDescription = closeLabel)
                        }
                        content()
                    }
                }
                LaunchedEffect(closeFocus) { closeFocus.requestFocus() }
            }
        }
    }
}

private val SidePanelWidth = 400.dp

/** The queue edits a transport surface offers, going to the player through the view model. */
@Composable
internal fun rememberQueueActions(
    viewModel: NowPlayingViewModel,
    onSeekClick: ((Int) -> Unit)? = null,
): QueueActions = remember(viewModel, onSeekClick) {
    QueueActions(
        onSkipTo = onSeekClick ?: viewModel::onSeekClick,
        onRemove = viewModel::removeFromQueue,
        onMove = viewModel::moveInQueue,
        onClear = viewModel::clearQueue,
    )
}

/**
 * The comments to list (the first page of the ordering picked, then the pages loaded after it)
 * and the paging state that goes with them.
 */
@Composable
internal fun rememberComments(
    nowPlaying: NowPlayingUiState,
    viewModel: NowPlayingViewModel,
): Pair<List<CommentMusicComments>, CommentPaging> {
    val showHot by viewModel.commentsShowHot.collectAsState()
    val more by viewModel.moreComments.collectAsState()
    val moreAvailable by viewModel.moreCommentsAvailable.collectAsState()
    val moreLoading by viewModel.moreCommentsLoading.collectAsState()
    val moreError by viewModel.moreCommentsError.collectAsState()
    val firstPage = nowPlaying.comments
    val comments = remember(firstPage, showHot, more) {
        (if (showHot) firstPage?.hotComments else firstPage?.comments).orEmpty() + more
    }
    val paging = CommentPaging(
        showHot = showHot,
        onShowHot = viewModel::setCommentsShowHot,
        moreAvailable = moreAvailable,
        moreLoading = moreLoading,
        moreError = moreError?.text,
        onLoadMore = viewModel::loadMoreComments,
    )
    return comments to paging
}
