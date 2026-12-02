package com.leejlredstar.redefinencm.kmp.util

import com.leejlredstar.redefinencm.kmp.data.local.LocalPlaylist
import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal sealed interface SettingsBackupImportResult {
    data object Imported : SettingsBackupImportResult
    data object Rejected : SettingsBackupImportResult
    data class SettingsSaveFailed(val cause: Exception) : SettingsBackupImportResult
    data class SettingsRefreshFailed(val cause: Exception) : SettingsBackupImportResult
    data class LibraryFailed(val cause: Exception) : SettingsBackupImportResult
}

private val settingsImportLock = Mutex()
private val importCount = MutableStateFlow(0)
private val importResult = MutableStateFlow<SettingsBackupImportResult?>(null)
internal val settingsImportCount = importCount.asStateFlow()
internal val settingsImportResult = importResult.asStateFlow()

internal fun consumeSettingsImportResult(result: SettingsBackupImportResult) {
    importResult.compareAndSet(result, null)
}

/** An import that has begun writing finishes independently of the settings page's lifetime.
 * Preferences and the library use different stores: report partial failure instead of promising
 * an atomic transaction across both. Imports are serialized, including across page recreation. */
internal suspend fun importSettingsBackup(
    json: String,
    applySettings: suspend (String) -> Boolean,
    flushSettings: suspend () -> Unit,
    /** Called after the values are staged and before the durable barrier. */
    onSettingsApplied: () -> Unit,
    /** Refresh after the durable result; this does not announce another user write intent. */
    reloadSettings: suspend () -> Unit,
    importLibrary: suspend (List<LocalPlaylist>) -> Result<Int>,
): SettingsBackupImportResult {
    currentCoroutineContext().ensureActive()
    importCount.update { it + 1 }
    try {
        return settingsImportLock.withLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                // Keep the result even when the original page's coroutine has been cancelled.
                performImport(json, applySettings, flushSettings, onSettingsApplied, reloadSettings, importLibrary)
                    .also { importResult.value = it }
            }
        }
    } finally { importCount.update { it - 1 } }
}

private suspend fun performImport(
    json: String,
    applySettings: suspend (String) -> Boolean,
    flushSettings: suspend () -> Unit,
    onSettingsApplied: () -> Unit,
    reloadSettings: suspend () -> Unit,
    importLibrary: suspend (List<LocalPlaylist>) -> Result<Int>,
): SettingsBackupImportResult {
    val settingsResult = settingsCommits.ordered settingsPhase@{
        var barrierStarted = false
        try {
            if (!applySettings(json)) return@settingsPhase SettingsBackupImportResult.Rejected
            // Revoke external lyric access before waiting for the storage barrier or playlists.
            onSettingsApplied()
            barrierStarted = true
            flushSettings()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            // A setter may throw after earlier keys were enqueued. Drain those writes and
            // report that settings may have been partially applied, not an invalid file.
            if (!barrierStarted) {
                try { flushSettings() } catch (cancelled: CancellationException) { throw cancelled }
                catch (barrierFailure: Exception) { if (failure !== barrierFailure) failure.addSuppressed(barrierFailure) }
            }
            try { reloadSettings() } catch (cancelled: CancellationException) { throw cancelled }
            catch (reloadFailure: Exception) { if (failure !== reloadFailure) failure.addSuppressed(reloadFailure) }
            return@settingsPhase SettingsBackupImportResult.SettingsSaveFailed(failure)
        }
        try {
            reloadSettings()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return@settingsPhase SettingsBackupImportResult.SettingsRefreshFailed(failure)
        }
        null
    }
    if (settingsResult != null) return settingsResult
    val playlists = withContext(Dispatchers.Default) { decodeBackupLocalLibrary(json) }.getOrElse {
        return SettingsBackupImportResult.LibraryFailed(IllegalArgumentException(strings.localPlaylistsInvalidData))
    }
    if (!playlists.isNullOrEmpty()) {
        try {
            importLibrary(playlists).getOrThrow()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return SettingsBackupImportResult.LibraryFailed(failure)
        }
    }
    return SettingsBackupImportResult.Imported
}
