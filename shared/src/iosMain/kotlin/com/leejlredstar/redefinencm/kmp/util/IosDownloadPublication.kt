@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.leejlredstar.redefinencm.kmp.util

import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.CancellationException
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSFileType
import platform.Foundation.NSFileTypeRegular
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.posix.remove
import platform.posix.rename

/** Called under the coordinator lock. No asynchronous callback may delete the final file. */
internal fun publishIosDownload(
    temporaryUrl: NSURL,
    directory: String,
    fileName: String,
    taskIdentifier: ULong,
    onProgress: (Long) -> Unit,
    onReadyToPublish: () -> Boolean,
): DownloadedSongFile {
    require(isValidIosDownloadFileName(fileName)) { strings.downloadFileNameInvalid }
    val temporaryPath = temporaryUrl.path ?: error(strings.downloadFileSaveFailed)
    val bytes = iosRegularDownloadFileSize(temporaryPath) ?: error(strings.downloadFileSaveFailed)
    check(bytes > 0L) { strings.downloadEmptyNotSaved }
    onProgress(bytes)
    if (!onReadyToPublish()) throw CancellationException(strings.downloadCanceledNotSaved)

    val targetPath = "$directory/$fileName"
    val partPath = "$targetPath.$taskIdentifier.${NSUUID.UUID().UUIDString}.part"
    val manager = NSFileManager.defaultManager
    val attributes = manager.attributesOfItemAtPath(targetPath, error = null)
    check(attributes == null || attributes[NSFileType] == NSFileTypeRegular) { strings.backgroundDownloadSaveFailed }
    // A restored task can finish after another task already saved this song.
    if ((iosRegularDownloadFileSize(targetPath) ?: 0L) <= 0L) {
        val moved = manager.moveItemAtURL(temporaryUrl, NSURL.fileURLWithPath(partPath), error = null)
        check(moved) { strings.backgroundDownloadMoveFailed }
        try {
            check(rename(partPath, targetPath) == 0) { strings.backgroundDownloadSaveFailed }
        } finally {
            // Never unlink a pre-existing staging path, a different task's bytes, or final audio.
            remove(partPath)
        }
    }
    return DownloadedSongFile(fileName, NSURL.fileURLWithPath(targetPath).absoluteString)
}

internal fun iosRegularDownloadFileSize(path: String): Long? {
    val attributes = NSFileManager.defaultManager.attributesOfItemAtPath(path, error = null) ?: return null
    if (attributes[NSFileType] != NSFileTypeRegular) return null
    return (attributes[NSFileSize] as? NSNumber)?.longLongValue
}

internal fun isValidIosDownloadFileName(fileName: String): Boolean = managedAudioSongId(fileName) != null
