package com.leejlredstar.redefinencm.kmp.util

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import com.leejlredstar.redefinencm.kmp.i18n.strings
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform

actual object LocalMediaAssetStorage {
    private val mutex = Mutex()

    actual suspend fun replaceLyrics(
        songId: Long,
        files: List<LocalTextMediaAsset>,
        canPublish: () -> Boolean,
    ) {
        val validated = validateLocalLyricAssets(songId, files)
        mutex.withLock {
            withContext(Dispatchers.IO) {
                val context = KoinPlatform.getKoin().get<Context>()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    replaceMediaStoreLyrics(context, songId, validated, canPublish)
                } else {
                    replaceLegacyLyrics(songId, validated, canPublish)
                }
            }
        }
    }

    actual suspend fun readLyrics(
        songId: Long,
        fileNames: Set<String>,
        canRead: () -> Boolean,
    ): List<LocalTextMediaAsset> {
        val requestedFileNames = validateLocalLyricFileNames(songId, fileNames)
        if (requestedFileNames.isEmpty()) return emptyList()
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                if (!canRead()) return@withContext emptyList()
                val context = KoinPlatform.getKoin().get<Context>()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    queryMediaStoreAssetRows(context, songId)
                        .filter { it.fileName in requestedFileNames }
                        .sortedBy { it.fileName }
                        .map { row ->
                            if (!canRead()) return@withContext emptyList()
                            val content = context.contentResolver.openInputStream(row.uri)
                                ?.bufferedReader(Charsets.UTF_8)
                                ?.use { it.readText() }
                                ?: error(strings.localLyricsUnreadable(row.fileName))
                            LocalTextMediaAsset(row.fileName, content)
                        }
                } else {
                    legacyAssetFiles(songId, ::isLocalLyricSidecarFileName)
                        .filter { it.name in requestedFileNames }
                        .sortedBy { it.name }
                        .map { if (!canRead()) return@withContext emptyList(); LocalTextMediaAsset(it.name, it.readText(Charsets.UTF_8)) }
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
            withContext(Dispatchers.IO) {
                val context = KoinPlatform.getKoin().get<Context>()
                replacePrivateArtwork(context, songId, fileName, bytes)
                deleteSharedArtwork(context, songId)
                fileName
            }
        }
    }

    actual suspend fun inspect(songId: Long): LocalMediaAssetSnapshot {
        requireLocalMediaSongId(songId)
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val context = KoinPlatform.getKoin().get<Context>()
                migrateSharedArtworkToPrivate(context, songId)
                val sharedNames = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    queryMediaStoreAssetRows(context, songId).map { it.fileName }
                } else {
                    legacyAssetFileNames()
                }
                localMediaAssetSnapshot(
                    songId,
                    sharedNames + privateArtworkFileNames(context),
                )
            }
        }
    }

    actual suspend fun inspectAll(songIds: Collection<Long>): Map<Long, LocalMediaAssetSnapshot> {
        songIds.forEach(::requireLocalMediaSongId)
        if (songIds.isEmpty()) return emptyMap()
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val context = KoinPlatform.getKoin().get<Context>()
                val ids = songIds.toSet()
                var sharedNames = sharedAssetFileNames(context)
                // `inspect` moves artwork out of shared storage for every song it looks at;
                // one listing says which songs still keep artwork there, so only those pay for
                // the migration and its per-song MediaStore query.
                val stillShared = sharedNames
                    .mapNotNullTo(HashSet()) { fileName ->
                        leadingLocalMediaSongId(fileName)
                            ?.takeIf { it in ids && isLocalArtworkSidecarFileName(it, fileName) }
                    }
                if (stillShared.isNotEmpty()) {
                    stillShared.forEach { migrateSharedArtworkToPrivate(context, it) }
                    sharedNames = sharedAssetFileNames(context)
                }
                localMediaAssetSnapshots(ids, sharedNames + privateArtworkFileNames(context))
            }
        }
    }

    actual suspend fun resolveArtworkUri(songId: Long): String? {
        requireLocalMediaSongId(songId)
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val context = KoinPlatform.getKoin().get<Context>()
                migrateSharedArtworkToPrivate(context, songId)
                privateArtworkFiles(context, songId)
                    .sortedBy { it.name }
                    .firstOrNull()
                    ?.let { file ->
                        FileProvider.getUriForFile(
                            context,
                            "${context.packageName}.fileprovider",
                            file,
                        ).toString()
                    }
            }
        }
    }

    actual fun releaseArtworkUri(uri: String) = Unit

    actual suspend fun deleteAssets(songId: Long): Boolean {
        requireLocalMediaSongId(songId)
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                val context = KoinPlatform.getKoin().get<Context>()
                val sharedDeleted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    deleteMediaStoreAssets(context, songId) { id, name ->
                        isLocalLyricSidecarFileName(id, name) ||
                            isLocalArtworkSidecarFileName(id, name) ||
                            isLocalMediaAssetTransactionFileName(id, name)
                    }
                } else {
                    val files = legacyAssetFiles(songId, ::isLocalLyricSidecarFileName) +
                        legacyAssetFiles(songId, ::isLocalArtworkSidecarFileName) +
                        legacyAssetFiles(songId, ::isLocalMediaAssetTransactionFileName)
                    files.forEach(::deleteLocalMediaAssetOrThrow)
                    files.isNotEmpty()
                }
                deletePrivateArtworkAssets(context, songId) || sharedDeleted
            }
        }
    }
}

private data class AndroidMediaAssetRow(
    val fileName: String,
    val uri: Uri,
)

private data class AndroidMediaAssetBackup(
    val uri: Uri,
    val originalFileName: String,
)

private fun migrateSharedArtworkToPrivate(
    context: Context,
    songId: Long,
) {
    val existingPrivate = privateArtworkFiles(context, songId)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val sharedRows = queryMediaStoreAssetRows(context, songId)
            .filter { isLocalArtworkSidecarFileName(songId, it.fileName) }
            .sortedBy { it.fileName }
        if (sharedRows.isEmpty()) return
        if (existingPrivate.isEmpty()) {
            val source = sharedRows.first()
            val bytes = context.contentResolver.openInputStream(source.uri)
                ?.use { it.readBytesAtMost(MAX_MIGRATED_ARTWORK_BYTES) }
                ?: error(strings.legacyCoverUnreadable(source.fileName))
            check(bytes.isNotEmpty()) {
                strings.legacyCoverEmpty(source.fileName)
            }
            replacePrivateArtwork(context, songId, source.fileName, bytes)
        }
    } else {
        val sharedFiles = legacyAssetFiles(songId, ::isLocalArtworkSidecarFileName)
            .sortedBy { it.name }
        if (sharedFiles.isEmpty()) return
        if (existingPrivate.isEmpty()) {
            val source = sharedFiles.first()
            val bytes = source.inputStream().use {
                it.readBytesAtMost(MAX_MIGRATED_ARTWORK_BYTES)
            }
            check(bytes.isNotEmpty()) {
                strings.legacyCoverEmpty(source.name)
            }
            replacePrivateArtwork(context, songId, source.name, bytes)
        }
    }
    deleteSharedArtwork(context, songId)
}

private fun replacePrivateArtwork(
    context: Context,
    songId: Long,
    fileName: String,
    bytes: ByteArray,
) {
    replaceLocalMediaAssetFiles(
        directory = ensureAndroidPrivateArtworkDirectory(
            context.getExternalFilesDir(null) ?: context.filesDir,
        ),
        replacements = listOf(LocalMediaAssetWrite(fileName, bytes)),
        // Not one directory listing: a cover written before the app moved to external storage
        // is still in the internal files directory, and both have to be displaced.
        displaced = privateArtworkFiles(context, songId),
        move = ::renameLegacyAsset,
    )
}

private fun deleteSharedArtwork(
    context: Context,
    songId: Long,
): Boolean =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        deleteMediaStoreAssets(context, songId, ::isLocalArtworkSidecarFileName)
    } else {
        val files = legacyAssetFiles(songId, ::isLocalArtworkSidecarFileName)
        val deletedPaths = files.map { it.absolutePath }.toTypedArray()
        files.forEach(::deleteLocalMediaAssetOrThrow)
        if (deletedPaths.isNotEmpty()) {
            MediaScannerConnection.scanFile(context, deletedPaths, null, null)
        }
        files.isNotEmpty()
    }

private fun privateArtworkFiles(
    context: Context,
    songId: Long,
): List<File> =
    privateArtworkDirectories(context)
        .asSequence()
        .flatMap { directory ->
            checkNotNull(directory.listFiles()) {
                strings.coverFolderUnreadable(directory)
            }.asSequence()
        }
        .filter(::isAndroidRegularFile)
        .filter { isLocalArtworkSidecarFileName(songId, it.name) }
        .toList()

/** Every non-pending name in shared storage; transaction files start with `.` and carry no id. */
private fun sharedAssetFileNames(context: Context): List<String> =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        queryAllMediaStoreRows(context).map { it.fileName }
    } else {
        legacyAssetFileNames()
    }

private fun privateArtworkFileNames(context: Context): List<String> =
    privateArtworkDirectories(context)
        .asSequence()
        .flatMap { directory ->
            checkNotNull(directory.listFiles()) {
                strings.coverFolderUnreadable(directory)
            }.asSequence()
        }
        .filter(::isAndroidRegularFile)
        .map { it.name }
        .toList()

private fun deletePrivateArtworkAssets(
    context: Context,
    songId: Long,
): Boolean {
    val files = privateArtworkDirectories(context)
        .asSequence()
        .flatMap { directory ->
            checkNotNull(directory.listFiles()) {
                strings.coverFolderUnreadable(directory)
            }.asSequence()
        }
        .filter(::isAndroidRegularFile)
        .filter {
            isLocalArtworkSidecarFileName(songId, it.name) ||
                isLocalMediaAssetTransactionFileName(songId, it.name)
        }
        .toList()
    files.forEach(::deleteLocalMediaAssetOrThrow)
    return files.isNotEmpty()
}

private fun privateArtworkDirectories(context: Context): List<File> =
    listOfNotNull(context.getExternalFilesDir(null), context.filesDir)
        .distinctBy { it.absolutePath }
        .map { File(it, ANDROID_LOCAL_ARTWORK_SUBDIR) }
        .filter(File::exists)
        .onEach { directory ->
            check(directory.isDirectory) {
                strings.coverFolderNotDirectory(directory)
            }
            recoverLocalMediaAssetBackups(directory, strings.downloadFolder, ::renameLegacyAsset)
        }

internal fun ensureAndroidPrivateArtworkDirectory(storageRoot: File): File {
    val directory = File(storageRoot, ANDROID_LOCAL_ARTWORK_SUBDIR)
    check(directory.isDirectory || directory.mkdirs()) {
        strings.coverFolderCreateFailed(directory)
    }
    val noMedia = File(directory, ANDROID_NO_MEDIA_FILE_NAME)
    check(noMedia.isFile || noMedia.createNewFile()) {
        strings.noMediaFileCreateFailed(noMedia)
    }
    return directory
}

private fun InputStream.readBytesAtMost(maxBytes: Int): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var total = 0
    while (true) {
        val read = read(buffer)
        if (read < 0) return output.toByteArray()
        total += read
        check(total <= maxBytes) {
            strings.legacyCoverTooLarge(maxBytes / (1024 * 1024))
        }
        output.write(buffer, 0, read)
    }
}

private fun replaceMediaStoreLyrics(
    context: Context,
    songId: Long,
    files: List<LocalTextMediaAsset>,
    canPublish: () -> Boolean,
) {
    val inserted = mutableListOf<Pair<Uri, String>>()
    val backups = mutableListOf<AndroidMediaAssetBackup>()
    try {
        files.forEach { file ->
            val uri = insertPendingMediaStoreAsset(
                context = context,
                fileName = temporaryMediaStoreAssetName(file.fileName),
                mimeType = androidLyricMimeType(file.fileName),
                bytes = file.content.encodeToByteArray(),
            )
            inserted += uri to file.fileName
        }
        requireLyricPublishAllowed(canPublish)
        backupMediaStoreAssets(
            context = context,
            songId = songId,
            predicate = ::isLocalLyricSidecarFileName,
            backups = backups,
        )
        inserted.forEach { (uri, targetName) ->
            requireLyricPublishAllowed(canPublish)
            publishMediaStoreAsset(context, uri, targetName)
        }
    } catch (failure: Throwable) {
        rollbackMediaStoreReplacement(
            context = context,
            inserted = inserted.map { it.first },
            backups = backups,
            failure = failure,
        )
        throw failure
    }
    deleteMediaStoreBackups(context, backups)
}

private fun backupMediaStoreAssets(
    context: Context,
    songId: Long,
    predicate: (Long, String) -> Boolean,
    backups: MutableList<AndroidMediaAssetBackup>,
) {
    queryAllMediaStoreRows(context)
        .filter { predicate(songId, it.fileName) }
        .forEach { row ->
            val backup = AndroidMediaAssetBackup(
                uri = row.uri,
                originalFileName = row.fileName,
            )
            backups += backup
            val values = ContentValues().apply {
                put(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    backupMediaStoreAssetName(row.fileName),
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            check(context.contentResolver.update(row.uri, values, null, null) == 1) {
                strings.lyricsBackupFailed(row.fileName)
            }
        }
}

private fun rollbackMediaStoreReplacement(
    context: Context,
    inserted: List<Uri>,
    backups: List<AndroidMediaAssetBackup>,
    failure: Throwable,
) {
    inserted.forEach { uri ->
        runCatching {
            context.contentResolver.delete(uri, null, null)
        }.exceptionOrNull()?.let(failure::addSuppressed)
    }
    backups.forEach { backup ->
        runCatching {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, backup.originalFileName)
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            check(context.contentResolver.update(backup.uri, values, null, null) == 1) {
                strings.lyricsRestoreFailed(backup.originalFileName)
            }
        }.exceptionOrNull()?.let(failure::addSuppressed)
    }
}

private fun deleteMediaStoreBackups(
    context: Context,
    backups: List<AndroidMediaAssetBackup>,
) {
    backups.forEach { backup ->
        runCatching {
            context.contentResolver.delete(backup.uri, null, null)
        }
    }
}

private fun queryMediaStoreAssetRows(
    context: Context,
    songId: Long,
): List<AndroidMediaAssetRow> {
    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val cursor = context.contentResolver.query(
        collection,
        arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
        ),
        "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND " +
            "${MediaStore.MediaColumns.IS_PENDING} = 0",
        arrayOf(DOWNLOAD_RELATIVE_PATH),
        "${MediaStore.MediaColumns.DISPLAY_NAME} ASC",
    ) ?: error("MediaStore query returned no cursor")
    return cursor.use {
        val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
        val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        buildList {
            while (cursor.moveToNext()) {
                val fileName = cursor.getString(nameIndex) ?: continue
                if (
                    !isLocalLyricSidecarFileName(songId, fileName) &&
                    !isLocalArtworkSidecarFileName(songId, fileName)
                ) continue
                add(
                    AndroidMediaAssetRow(
                        fileName = fileName,
                        uri = ContentUris.withAppendedId(collection, cursor.getLong(idIndex)),
                    )
                )
            }
        }
    }
}

private fun deleteMediaStoreAssets(
    context: Context,
    songId: Long,
    predicate: (Long, String) -> Boolean,
): Boolean {
    val rows = queryAllMediaStoreRows(context)
        .filter { predicate(songId, it.fileName) }
    rows.forEach { row ->
        check(context.contentResolver.delete(row.uri, null, null) > 0) {
            strings.lyricsOrCoverDeleteFailed(row.fileName)
        }
    }
    return rows.isNotEmpty()
}

private fun queryAllMediaStoreRows(context: Context): List<AndroidMediaAssetRow> {
    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val cursor = context.contentResolver.query(
        collection,
        arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
        ),
        "${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
        arrayOf(DOWNLOAD_RELATIVE_PATH),
        null,
    ) ?: error("MediaStore query returned no cursor")
    return cursor.use {
        val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
        val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        buildList {
            while (cursor.moveToNext()) {
                val fileName = cursor.getString(nameIndex) ?: continue
                add(
                    AndroidMediaAssetRow(
                        fileName = fileName,
                        uri = ContentUris.withAppendedId(collection, cursor.getLong(idIndex)),
                    )
                )
            }
        }
    }
}

private fun insertPendingMediaStoreAsset(
    context: Context,
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
): Uri {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
        put(MediaStore.MediaColumns.RELATIVE_PATH, DOWNLOAD_RELATIVE_PATH)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = context.contentResolver.insert(
        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
        values,
    ) ?: error(strings.lyricsFileCreateFailed(fileName))
    try {
        context.contentResolver.openOutputStream(uri, "w")?.use { output ->
            output.write(bytes)
            output.flush()
        } ?: error(strings.lyricsFileWriteFailed(fileName))
        return uri
    } catch (failure: Throwable) {
        context.contentResolver.delete(uri, null, null)
        throw failure
    }
}

private fun publishMediaStoreAsset(
    context: Context,
    uri: Uri,
    fileName: String,
) {
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        put(MediaStore.MediaColumns.IS_PENDING, 0)
    }
    check(context.contentResolver.update(uri, values, null, null) == 1) {
        strings.lyricsFileFinishSaveFailed
    }
    // A file this app cannot see may already hold the name; MediaStore then picks another one,
    // under which the sidecar would never be found.
    check(mediaStoreDisplayName(context, uri) == fileName) { strings.lyricsNameTaken(fileName) }
}

private fun temporaryMediaStoreAssetName(targetName: String): String =
    ".$targetName.${UUID.randomUUID()}.asset-pending"

private fun backupMediaStoreAssetName(targetName: String): String =
    ".$targetName.${UUID.randomUUID()}.asset-backup"

internal fun androidLyricMimeType(fileName: String): String = when {
    fileName.endsWith(".ttml", ignoreCase = true) -> "application/ttml+xml"
    fileName.endsWith(".yrc", ignoreCase = true) -> "application/x-yrc"
    fileName.endsWith(".lrc", ignoreCase = true) -> "application/x-lrc"
    else -> error(strings.lyricsFileTypeUnsupported(fileName))
}

private fun replaceLegacyLyrics(
    songId: Long,
    files: List<LocalTextMediaAsset>,
    canPublish: () -> Boolean,
) {
    replaceLocalMediaAssetFiles(
        directory = ensureLegacyAssetDirectory(),
        replacements = files.map {
            LocalMediaAssetWrite(it.fileName, it.content.encodeToByteArray())
        },
        displaced = legacyAssetFiles(songId, ::isLocalLyricSidecarFileName),
        move = ::renameLegacyAsset,
        canPublish = canPublish,
    )
}

/**
 * The pre-Android 10 publish step.
 *
 * Desktop moves atomically through `java.nio.file`, which needs API 26 while this module's
 * minSdk is 24, so the legacy path renames. Same directory, same filesystem, so the rename is a
 * metadata update rather than a copy either way.
 */
private fun renameLegacyAsset(source: File, target: File) {
    check(source.renameTo(target)) {
        strings.lyricsOrCoverMoveFailed(source.name)
    }
}

private val LEGACY_DOWNLOAD_DIRECTORY_LABEL: String get() = strings.downloadFolder

private fun recoverLegacyAssetDirectory(): File = legacyAssetDirectory().also { directory ->
    recoverLocalMediaAssetBackups(directory, LEGACY_DOWNLOAD_DIRECTORY_LABEL, ::renameLegacyAsset)
}

private fun legacyAssetFileNames(): List<String> =
    localMediaAssetFileNames(recoverLegacyAssetDirectory(), LEGACY_DOWNLOAD_DIRECTORY_LABEL)

private fun legacyAssetFiles(
    songId: Long,
    predicate: (Long, String) -> Boolean,
): List<File> = localMediaAssetFiles(
    directory = recoverLegacyAssetDirectory(),
    songId = songId,
    label = LEGACY_DOWNLOAD_DIRECTORY_LABEL,
    predicate = predicate,
)

private fun legacyAssetDirectory(): File =
    Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS + "/$DOWNLOAD_SUBDIR",
    )

private fun ensureLegacyAssetDirectory(): File =
    ensureLocalMediaAssetDirectory(legacyAssetDirectory(), LEGACY_DOWNLOAD_DIRECTORY_LABEL)

private const val ANDROID_NO_MEDIA_FILE_NAME = ".nomedia"
private const val MAX_MIGRATED_ARTWORK_BYTES = 16 * 1024 * 1024
