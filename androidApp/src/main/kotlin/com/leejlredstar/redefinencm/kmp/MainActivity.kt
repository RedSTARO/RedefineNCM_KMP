package com.leejlredstar.redefinencm.kmp

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.drawable.ColorDrawable
import com.leejlredstar.redefinencm.kmp.ui.theme.ThemeMode
import com.leejlredstar.redefinencm.kmp.ui.theme.androidLaunchBackgroundColor
import com.leejlredstar.redefinencm.kmp.util.SettingKeys
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.leejlredstar.redefinencm.kmp.download.DownloadNotificationIntents
import com.leejlredstar.redefinencm.kmp.download.SongDownloadManager
import com.leejlredstar.redefinencm.kmp.notification.NowPlayingNotificationIntents
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestoreState
import com.leejlredstar.redefinencm.kmp.player.PlayerStatusRestorer
import com.leejlredstar.redefinencm.kmp.util.PlatformSettings
import com.leejlredstar.redefinencm.kmp.util.requiresLegacyDownloadWritePermission
import com.leejlredstar.redefinencm.kmp.viewmodel.MainViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.cancellation.CancellationException
import org.koin.android.ext.android.get
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import com.leejlredstar.redefinencm.kmp.ui.component.PlaybackLoadFailure
import com.leejlredstar.redefinencm.kmp.ui.component.SettingsLoadFailure
import com.leejlredstar.redefinencm.kmp.ui.component.StartupPermissionRationale

class MainActivity : ComponentActivity() {

    /**
     * 官方 Media3 模式（也是原版的做法）：UI 侧建立 MediaController 连接。
     * 连接会 bind 起 PlaybackService，并把会话置入"用户参与"生命周期：
     * Media3 的原生媒体通知（MediaStyle 封面/进度条/控制）与前台升降级
     * 由此驱动。没有任何 controller 连接时通知管理不会激活，表现为
     * "只有歌词通知、没有媒体通知"。
     * UI 的播放控制仍走进程内共享的 ExoPlayer（Koin 单例），controller
     * 只为生命周期而存在。
     */
    private var controllerFuture: ListenableFuture<MediaController>? = null

    /** Permissions waiting on the in-app explanation; empty when nothing is being asked. */
    private var pendingPermissions by mutableStateOf<List<String>>(emptyList())
    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) {
        lifecycleScope.launch {
            runCatching {
                get<PlatformSettings>().awaitLoaded()
                get<SongDownloadManager>().syncWithLocalLibrary()
            }
        }
    }

    private var startupJob: Job? = null
    private var startupComplete = false
    private val microphoneWindowActive = MutableStateFlow(false)

    /**
     * Whether this activity's launch intent was acted on. Kept across process death: Android gives
     * a recreated activity its original intent again (clearing it here changes only this process's
     * copy), and a notification tap would reopen the player over the restored pages each time.
     */
    private var launchNavigationHandled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        launchNavigationHandled = savedInstanceState?.getBoolean(KEY_LAUNCH_NAVIGATION_HANDLED) == true ||
            // Reopened from Recents after Back finished it, which leaves no saved state.
            intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        startUp()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCH_NAVIGATION_HANDLED, launchNavigationHandled)
    }

    private fun startUp(retryPlayback: Boolean = false) {
        if (startupComplete || startupJob?.isActive == true) return
        startupJob = lifecycleScope.launch {
            val settings = try {
                get<PlatformSettings>().also { it.awaitLoaded() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Nothing below may start on defaults; the screen offers to read them again.
                System.err.println("Settings could not be read at startup: ${failure.message}")
                // The process-wide restorer may also have seen the failed settings read.
                setContent { SettingsLoadFailure(onRetry = { startUp(retryPlayback = true) }) }
                return@launch
            }
            // API 24-30 cannot persist a system-splash override. Match the activity background
            // as soon as DataStore is ready instead of waiting through queue restoration.
            val dark = when (ThemeMode.fromWireValue(settings.getString(SettingKeys.THEME_MODE, ""))) {
                ThemeMode.Light -> false
                ThemeMode.Dark -> true
                ThemeMode.System -> resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            }
            window.setBackgroundDrawable(ColorDrawable(androidLaunchBackgroundColor(dark)))
            val restored = try {
                get<PlayerStatusRestorer>().awaitRestored(retryFailed = retryPlayback) is PlayerStatusRestoreState.Restored
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                System.err.println("Playback startup failed: ${failure::class.simpleName}")
                false
            }
            if (!restored) {
                setContent { PlaybackLoadFailure(onRetry = { startUp(retryPlayback = true) }) }
                return@launch
            }

            // 服务、播放器和 UI 都只能在 DataStore 初始快照就绪后创建；否则同步 getter
            // 会合法地返回默认值，并把错误的音量/服务器配置固化进进程级单例。控制器也
            // 必须等队列恢复完成：PlaybackService 在恢复前拒绝同步 onGetSession，
            // MediaController 的首次连接一旦被拒绝不会自动重试，原生媒体通知也不会激活。
            startService(Intent(this@MainActivity, PlaybackService::class.java))
            controllerFuture = MediaController.Builder(
                this@MainActivity,
                SessionToken(
                    this@MainActivity,
                    ComponentName(this@MainActivity, PlaybackService::class.java),
                ),
            ).buildAsync()

            startupComplete = true
            if (lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) syncDownloadsOnResume()
            requestRuntimePermissions()
            if (!launchNavigationHandled) {
                handleNavigationIntent(intent)
                launchNavigationHandled = true
            }
            setContent {
                AndroidWindowAwareApp(this@MainActivity, microphoneWindowActive)
                LaunchedEffect(Unit) {
                    // A fully drawn report means successful startup content, not the splash or
                    // retry screen. Wait for a frame after the content was applied.
                    withFrameNanos { }
                    withFrameNanos { }
                    reportFullyDrawn()
                }
                val pending = pendingPermissions
                if (pending.isNotEmpty()) {
                    StartupPermissionRationale(
                        needsNotifications = Manifest.permission.POST_NOTIFICATIONS in pending,
                        needsAudioLibrary = pending.any { it != Manifest.permission.POST_NOTIFICATIONS },
                        onContinue = {
                            markPermissionRationaleAnswered()
                            pendingPermissions = emptyList()
                            permissionLauncher.launch(pending.toTypedArray())
                        },
                        onLater = {
                            markPermissionRationaleAnswered()
                            pendingPermissions = emptyList()
                        },
                    )
                }
            }
        }
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        microphoneWindowActive.value = isTopResumedActivity
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // API 28 can also multi-resume, but has no top-resumed callback.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) microphoneWindowActive.value = hasFocus
    }

    override fun onResume() {
        super.onResume()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) microphoneWindowActive.value = hasWindowFocus()
        if (startupComplete) syncDownloadsOnResume()
    }

    private fun syncDownloadsOnResume() {
        lifecycleScope.launch {
            try {
                val downloads = get<SongDownloadManager>()
                downloads.syncWithLocalLibrary()
                // Downloads queued while the app was in the background could not start the
                // foreground service then; in front again, they can.
                downloads.resumeQueuedWork()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                System.err.println("Could not resume downloads: ${failure::class.simpleName}")
            }
        }
    }

    override fun onPause() {
        microphoneWindowActive.value = false
        // 与原版 MainActivity.onPause 一致：离开前台时保存播放状态（队列/索引/进度/随机）
        if (startupComplete) lifecycleScope.launch {
            runCatching {
                val settings = get<PlatformSettings>()
                // Unread settings have nothing to flush, and the player was never restored.
                settings.awaitLoaded()
                settings.flush()
                get<MainViewModel>().savePlayerStatus()
            }.onFailure { error ->
                System.err.println("Failed to flush settings before pause: ${error.message}")
            }
        }
        super.onPause()
    }

    override fun onDestroy() {
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (startupComplete) handleNavigationIntent(intent) else launchNavigationHandled = false
    }

    private fun requestRuntimePermissions() {
        val permissions = buildList {
            if (
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                !hasPermission(Manifest.permission.POST_NOTIFICATIONS)
            ) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (!hasPermission(Manifest.permission.READ_MEDIA_AUDIO)) {
                    add(Manifest.permission.READ_MEDIA_AUDIO)
                }
            } else {
                if (!hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)) {
                    add(Manifest.permission.READ_EXTERNAL_STORAGE)
                }
                if (
                    requiresLegacyDownloadWritePermission(
                        sdkInt = Build.VERSION.SDK_INT,
                        permissionGranted = hasPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE),
                    )
                ) {
                    add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }
        }
        if (permissions.isEmpty()) return
        // Explained once, in the app's words, and then left to the user: after an answer the
        // prompts do not come back at every launch. System settings can still grant them.
        if (startupPreferences().getBoolean(KEY_PERMISSION_RATIONALE_ANSWERED, false)) return
        pendingPermissions = permissions
    }

    private fun startupPreferences() = getSharedPreferences(STARTUP_PREFERENCES, MODE_PRIVATE)

    private fun markPermissionRationaleAnswered() {
        startupPreferences().edit().putBoolean(KEY_PERMISSION_RATIONALE_ANSWERED, true).apply()
    }

    private companion object {
        const val STARTUP_PREFERENCES = "startup"
        const val KEY_PERMISSION_RATIONALE_ANSWERED = "permissionRationaleAnswered"
        const val KEY_LAUNCH_NAVIGATION_HANDLED = "launchNavigationHandled"
    }

    private fun hasPermission(permission: String): Boolean =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    private fun handleNavigationIntent(intent: Intent?) {
        if (intent == null) return
        var consumed = false
        when {
            intent.action == DownloadNotificationIntents.ACTION_OPEN_DOWNLOADS ||
                intent.getBooleanExtra(DownloadNotificationIntents.EXTRA_OPEN_DOWNLOADS, false) -> {
                AppNavigationRequests.openDownloads()
                consumed = true
            }
            intent.action == NowPlayingNotificationIntents.ACTION_OPEN_NOW_PLAYING ||
                intent.getBooleanExtra(
                    NowPlayingNotificationIntents.EXTRA_OPEN_NOW_PLAYING,
                    false,
                ) -> {
                AppNavigationRequests.openNowPlaying()
                consumed = true
            }
        }
        if (consumed) {
            // Navigation intents are one-shot. Leaving them on the Activity would reopen the
            // full-screen player/downloads after a configuration change; after process death the
            // system's own copy comes back, which launchNavigationHandled covers.
            intent.action = null
            intent.removeExtra(DownloadNotificationIntents.EXTRA_OPEN_DOWNLOADS)
            intent.removeExtra(NowPlayingNotificationIntents.EXTRA_OPEN_NOW_PLAYING)
        }
    }
}
