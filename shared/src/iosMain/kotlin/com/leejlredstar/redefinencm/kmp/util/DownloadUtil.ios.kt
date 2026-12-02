@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.leejlredstar.redefinencm.kmp.util

import com.leejlredstar.redefinencm.kmp.i18n.strings
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileType
import platform.Foundation.NSFileTypeDirectory
import platform.posix.unlink
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask

private const val DOWNLOAD_SUBDIR = "RedefineNCM"

actual suspend fun scanDownloadedSongs(): DownloadScanResult = scanIosDownloadedSongs(::iosDownloadDirectoryPath)

/** The directory provider lets native file tests use a private temporary directory. */
internal fun scanIosDownloadedSongs(directory: () -> String): DownloadScanResult = runCatching {
    val dir = directory()
    val manager = NSFileManager.defaultManager
    if (!manager.fileExistsAtPath(dir)) return@runCatching emptyList()
    check(isIosDownloadDirectory(dir)) { strings.iosDownloadFolderUnreadable(dir) }
    val entries = manager.contentsOfDirectoryAtPath(dir, error = null)
        ?: error(strings.iosDownloadFolderUnreadable(dir))
    entries
        .asSequence()
        .mapNotNull { entry -> (entry as? String)?.toDownloadedSongSnapshot(dir) }
        .sortedWith(
            compareByDescending<DownloadedSongSnapshot> { it.lastModifiedEpochMillis ?: 0L }
                .thenBy { it.id }
        )
        .toList()
}.fold(
    onSuccess = DownloadScanResult::Success,
    onFailure = { error -> DownloadScanResult.Failure(strings.iosDownloadFolderScanFailed, error) },
)

actual suspend fun deleteDownloadedSongFile(songId: Long): Boolean =
    deleteIosDownloadedSong(iosDownloadDirectoryPath(), songId)

internal fun deleteIosDownloadedSong(dir: String, songId: Long): Boolean {
    if (!isIosDownloadDirectory(dir)) return false
    val manager = NSFileManager.defaultManager
    val entries = manager.contentsOfDirectoryAtPath(dir, error = null).orEmpty()
    var deleted = false
    entries.forEach { entry ->
        val fileName = entry as? String ?: return@forEach
        if (managedAudioSongId(fileName) != songId) return@forEach
        val path = "$dir/$fileName"
        if (iosRegularDownloadFileSize(path) == null) return@forEach
        // unlink cannot turn a raced directory substitution into a recursive deletion.
        deleted = (unlink(path) == 0) || deleted
    }
    return deleted
}

/** A single-song lookup probes only the writer's fixed set of destination names. */
internal fun findIosDownloadedSong(dir: String, songId: Long): DownloadedSongSnapshot? {
    if (!isIosDownloadDirectory(dir)) return null
    return managedAudioExtensions.firstNotNullOfOrNull { extension ->
        "$songId.$extension".toDownloadedSongSnapshot(dir)
    }
}

internal fun isIosDownloadDirectory(path: String): Boolean =
    NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null)?.get(NSFileType) == NSFileTypeDirectory

internal fun iosDownloadDirectoryPath(): String {
    val documents = NSSearchPathForDirectoriesInDomains(
        NSDocumentDirectory,
        NSUserDomainMask,
        true,
    ).firstOrNull() as? String ?: error("Documents directory unavailable")
    return "$documents/$DOWNLOAD_SUBDIR"
}

internal fun ensureIosDownloadDirectory(): String {
    val dir = iosDownloadDirectoryPath()
    val manager = NSFileManager.defaultManager
    if (!manager.fileExistsAtPath(dir)) {
        val created = manager.createDirectoryAtPath(
            path = dir,
            withIntermediateDirectories = true,
            attributes = null,
            error = null,
        )
        if (!created) error(strings.downloadFolderCreateFailed)
    }
    check(isIosDownloadDirectory(dir)) { strings.downloadFolderCreateFailed }
    return dir
}

private fun String.toDownloadedSongSnapshot(dir: String): DownloadedSongSnapshot? {
    val songId = managedAudioSongId(this) ?: return null
    val path = "$dir/$this"
    val bytes = iosRegularDownloadFileSize(path)?.takeIf { it > 0L } ?: return null
    return DownloadedSongSnapshot(
        id = songId,
        fileName = this,
        uri = NSURL.fileURLWithPath(path).absoluteString,
        sizeBytes = bytes,
        lastModifiedEpochMillis = null,
    )
}

// Downloads land in Documents/RedefineNCM, which the Files app shows under the app's name
// (UIFileSharingEnabled and LSSupportsOpeningDocumentsInPlace in Info.plist).
actual val downloadsNeedExport: Boolean = false

actual suspend fun exportDownloadedSong(fileName: String, displayName: String) = Unit
