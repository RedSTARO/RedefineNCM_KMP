@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.leejlredstar.redefinencm.kmp.util

import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.convert
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSURL
import platform.Foundation.NSUUID
import platform.posix.fclose
import platform.posix.fflush
import platform.posix.fileno
import platform.posix.fopen
import platform.posix.fsync
import platform.posix.fwrite
import platform.posix.O_NOFOLLOW
import platform.posix.O_NONBLOCK
import platform.posix.O_RDONLY
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.close
import platform.posix.fstat
import platform.posix.open
import platform.posix.read
import platform.posix.stat

actual object LocalMediaAssetStorage {
    private val mutex = Mutex()

    actual suspend fun replaceLyrics(
        songId: Long,
        files: List<LocalTextMediaAsset>,
        canPublish: () -> Boolean,
    ) {
        val validated = validateLocalLyricAssets(songId, files)
        mutex.withLock {
            withContext(Dispatchers.Default) {
                val directory = ensureIosDownloadDirectory()
                val manager = NSFileManager.defaultManager
                val staged = mutableListOf<Pair<String, String>>()
                val backups = mutableListOf<Pair<String, String>>()
                val published = mutableListOf<String>()
                try {
                    validated.forEach { asset ->
                        val target = "$directory/${asset.fileName}"
                        val temporary = temporaryIosAssetPath(directory, asset.fileName)
                        staged += temporary to target
                        writeIosAsset(temporary, asset.content.encodeToByteArray())
                    }
                    requireLyricPublishAllowed(canPublish)
                    iosAssetFileNames(directory)
                        .filter { isLocalLyricSidecarFileName(songId, it) }
                        .forEach { fileName ->
                            val original = "$directory/$fileName"
                            val backup = backupIosAssetPath(directory, fileName)
                            check(manager.moveItemAtPath(original, backup, error = null)) {
                                strings.lyricsBackupFailed(fileName)
                            }
                            backups += backup to original
                        }
                    staged.forEach { (temporary, target) ->
                        requireLyricPublishAllowed(canPublish)
                        check(manager.moveItemAtPath(temporary, target, error = null)) {
                            strings.lyricsFileSaveFailed(target.substringAfterLast('/'))
                        }
                        published += target
                    }
                    backups.forEach { (backup, _) ->
                        manager.removeItemAtPath(backup, error = null)
                    }
                } catch (failure: Throwable) {
                    staged.forEach { (temporary, _) ->
                        manager.removeItemAtPath(temporary, error = null)
                    }
                    published.forEach { target ->
                        manager.removeItemAtPath(target, error = null)
                    }
                    backups.forEach { (backup, original) ->
                        if (manager.fileExistsAtPath(backup)) {
                            val restored = manager.moveItemAtPath(backup, original, error = null)
                            if (!restored) {
                                failure.addSuppressed(
                                    IllegalStateException(
                                        strings.lyricsRestoreFailed(original.substringAfterLast('/'))
                                    )
                                )
                            }
                        }
                    }
                    throw failure
                }
            }
        }
    }

    actual suspend fun readLyrics(
        songId: Long,
        fileNames: Set<String>,
        canRead: () -> Boolean,
    ): List<LocalTextMediaAsset> {
        val validatedNames = validateLocalLyricFileNames(songId, fileNames)
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                if (!canRead()) return@withContext emptyList()
                val directory = iosDownloadDirectoryPath()
                val manager = NSFileManager.defaultManager
                if (!manager.fileExistsAtPath(directory)) {
                    emptyList()
                } else {
                    iosAssetFileNames(directory)
                        .filter { isLocalLyricSidecarFileName(songId, it) }
                        .filter { it in validatedNames }
                        .sorted()
                        .map { fileName ->
                            LocalTextMediaAsset(
                                fileName = fileName,
                                content = if (canRead()) readIosAsset("$directory/$fileName").decodeToString() else return@withContext emptyList(),
                            )
                        }
                }
            }
        }
    }

    actual suspend fun replaceArtwork(
        songId: Long,
        fileExtension: String,
        mimeType: String,
        bytes: ByteArray,
    ): String {
        requireLocalMediaSongId(songId)
        val extension = validateLocalArtworkExtension(fileExtension, mimeType, bytes)
        val fileName = localArtworkFileName(songId, extension)
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                val directory = ensureIosDownloadDirectory()
                val manager = NSFileManager.defaultManager
                val temporary = temporaryIosAssetPath(directory, fileName)
                val target = "$directory/$fileName"
                val backups = mutableListOf<Pair<String, String>>()
                var published = false
                try {
                    writeIosAsset(temporary, bytes)
                    iosAssetFileNames(directory)
                        .filter { isLocalArtworkSidecarFileName(songId, it) }
                        .forEach { oldFileName ->
                            val original = "$directory/$oldFileName"
                            val backup = backupIosAssetPath(directory, oldFileName)
                            check(manager.moveItemAtPath(original, backup, error = null)) {
                                strings.coverFileBackupFailed(oldFileName)
                            }
                            backups += backup to original
                        }
                    check(manager.moveItemAtPath(temporary, target, error = null)) {
                        strings.coverFileSaveFailed(fileName)
                    }
                    published = true
                    backups.forEach { (backup, _) ->
                        manager.removeItemAtPath(backup, error = null)
                    }
                } catch (failure: Throwable) {
                    manager.removeItemAtPath(temporary, error = null)
                    if (published) manager.removeItemAtPath(target, error = null)
                    backups.forEach { (backup, original) ->
                        if (manager.fileExistsAtPath(backup)) {
                            val restored = manager.moveItemAtPath(backup, original, error = null)
                            if (!restored) {
                                failure.addSuppressed(
                                    IllegalStateException(
                                        strings.coverFileRestoreFailed(original.substringAfterLast('/'))
                                    )
                                )
                            }
                        }
                    }
                    throw failure
                }
                fileName
            }
        }
    }

    actual suspend fun inspect(songId: Long): LocalMediaAssetSnapshot {
        requireLocalMediaSongId(songId)
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                localMediaAssetSnapshot(songId, existingIosAssetFileNames())
            }
        }
    }

    actual suspend fun inspectAll(songIds: Collection<Long>): Map<Long, LocalMediaAssetSnapshot> {
        songIds.forEach(::requireLocalMediaSongId)
        if (songIds.isEmpty()) return emptyMap()
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                localMediaAssetSnapshots(songIds, existingIosAssetFileNames())
            }
        }
    }

    private fun existingIosAssetFileNames(): List<String> {
        val directory = iosDownloadDirectoryPath()
        return if (NSFileManager.defaultManager.fileExistsAtPath(directory)) {
            iosAssetFileNames(directory)
        } else {
            emptyList()
        }
    }

    actual suspend fun resolveArtworkUri(songId: Long): String? {
        requireLocalMediaSongId(songId)
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                val directory = iosDownloadDirectoryPath()
                val manager = NSFileManager.defaultManager
                if (!manager.fileExistsAtPath(directory)) {
                    null
                } else {
                    iosAssetFileNames(directory)
                        .filter { isLocalArtworkSidecarFileName(songId, it) }
                        .sorted()
                        .firstOrNull()
                        ?.let { NSURL.fileURLWithPath("$directory/$it").absoluteString }
                }
            }
        }
    }

    actual fun releaseArtworkUri(uri: String) = Unit

    actual suspend fun deleteAssets(songId: Long): Boolean {
        requireLocalMediaSongId(songId)
        return mutex.withLock {
            withContext(Dispatchers.Default) {
                val directory = iosDownloadDirectoryPath()
                val manager = NSFileManager.defaultManager
                if (!manager.fileExistsAtPath(directory)) {
                    false
                } else {
                    val files = iosAssetFileNames(directory).filter { fileName ->
                        isLocalLyricSidecarFileName(songId, fileName) ||
                            isLocalArtworkSidecarFileName(songId, fileName) ||
                            isLocalMediaAssetTransactionFileName(songId, fileName)
                    }
                    files.forEach { deleteIosAssetOrThrow("$directory/$it") }
                    files.isNotEmpty()
                }
            }
        }
    }
}

private fun iosAssetFileNames(directory: String): List<String> {
    check(isIosDownloadDirectory(directory)) { strings.iosDownloadFolderUnreadable(directory) }
    val entries = NSFileManager.defaultManager.contentsOfDirectoryAtPath(directory, error = null)
        ?: error(strings.iosDownloadFolderUnreadable(directory))
    return entries.mapNotNull { it as? String }
        .filter { iosRegularDownloadFileSize("$directory/$it") != null }
}

private fun temporaryIosAssetPath(directory: String, targetName: String): String =
    "$directory/.$targetName.${NSUUID.UUID().UUIDString}.asset-pending"

private fun backupIosAssetPath(directory: String, targetName: String): String =
    "$directory/.$targetName.${NSUUID.UUID().UUIDString}.asset-backup"

internal fun writeIosAsset(path: String, bytes: ByteArray) {
    val file = fopen(path, "wb")
        ?: error(strings.assetFileCreateFailed(path.substringAfterLast('/')))
    try {
        if (bytes.isNotEmpty()) {
            val written = bytes.usePinned { pinned ->
                fwrite(
                    pinned.addressOf(0),
                    1.convert(),
                    bytes.size.convert(),
                    file,
                )
            }
            check(written.toLong() == bytes.size.toLong()) {
                strings.assetFileIncomplete(path.substringAfterLast('/'))
            }
        }
        check(fflush(file) == 0) {
            strings.assetFileWriteFailed(path.substringAfterLast('/'))
        }
        check(fsync(fileno(file)) == 0) {
            strings.assetFileSyncFailed(path.substringAfterLast('/'))
        }
    } finally {
        fclose(file)
    }
}

internal const val MAX_IOS_LOCAL_ASSET_BYTES = 16 * 1024 * 1024

/** Size and reads refer to the same no-follow descriptor. Growth never expands the allocation. */
internal fun readIosAsset(path: String, maxBytes: Int = MAX_IOS_LOCAL_ASSET_BYTES): ByteArray = memScoped {
    require(maxBytes >= 0 && maxBytes <= MAX_IOS_LOCAL_ASSET_BYTES)
    val failure = { strings.assetFileReadFailed(path.substringAfterLast('/')) }
    val fd = open(path, O_RDONLY or O_NOFOLLOW or O_NONBLOCK)
    check(fd >= 0, failure)
    try {
        val attributes = alloc<stat>()
        check(fstat(fd, attributes.ptr) == 0 &&
            (attributes.st_mode.toInt() and S_IFMT) == S_IFREG, failure)
        val size = attributes.st_size
        check(size in 0L..maxBytes.toLong(), failure)
        val bytes = ByteArray(size.toInt())
        var position = 0
        bytes.usePinned { pinned ->
            while (position < bytes.size) {
                val remaining = bytes.size - position
                val count = read(fd, pinned.addressOf(position), remaining.convert())
                check(count > 0 && count <= remaining.toLong(), failure)
                position += count.toInt()
            }
        }
        val extra = ByteArray(1)
        check(extra.usePinned { read(fd, it.addressOf(0), 1.convert()) } == 0L, failure)
        bytes
    } finally {
        close(fd)
    }
}

private fun deleteIosAssetOrThrow(path: String) {
    val manager = NSFileManager.defaultManager
    check(!manager.fileExistsAtPath(path) || manager.removeItemAtPath(path, error = null)) {
        strings.lyricsOrCoverDeleteFailed(path.substringAfterLast('/'))
    }
}
