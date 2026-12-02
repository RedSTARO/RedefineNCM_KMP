package com.leejlredstar.redefinencm.kmp.util

import android.content.ContentResolver
import android.os.Bundle
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.system.Os
import com.leejlredstar.redefinencm.kmp.i18n.strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.koin.mp.KoinPlatform
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import kotlin.coroutines.coroutineContext

/**
 * Android actual：应用内流式下载，不使用系统 DownloadManager。
 * Android 10+ 通过 MediaStore 写入 Downloads/RedefineNCM/，旧系统写公共下载目录。
 */
actual object SongDownloader {
    actual fun discardPartial(songId: Long) {
        val context = KoinPlatform.getKoin().get<Context>()
        deletePartialDownloads(context, songId)
    }

    actual suspend fun download(
        item: DownloadRequestItem,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
        onReadyToPublish: () -> Boolean,
    ): DownloadedSongFile = withContext(Dispatchers.IO) {
        require(item.url.isNotBlank()) { strings.downloadUrlEmpty }

        val context = KoinPlatform.getKoin().get<Context>()
        val requestedExtension = managedAudioExtensionFromUrl(item.url)
        val partialFile = partialDownloadFile(context, item)

        findDownloadedSongSnapshot(item.id)?.let { existing ->
            if (!onReadyToPublish()) throw CancellationException(strings.downloadCanceledNotSaved)
            deletePartialDownloads(context, item.id)
            return@withContext DownloadedSongFile(
                fileName = existing.fileName,
                uri = existing.uri,
            )
        }

        val fileExtension = downloadToPartialFile(
            item = item,
            partialFile = partialFile,
            requestedRepresentationKey = item.representationKey,
            requestedExtension = requestedExtension,
            onProgress = onProgress,
        )
        if (!onReadyToPublish()) throw CancellationException(strings.downloadCanceledNotSaved)
        val fileName = "${item.id}.$fileExtension"

        withContext(NonCancellable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                publishViaMediaStore(context, item.id, partialFile, fileName)
            } else {
                publishLegacyFile(partialFile, fileName)
            }
        }
    }
}

private suspend fun downloadToPartialFile(
    item: DownloadRequestItem,
    partialFile: File,
    requestedRepresentationKey: String,
    requestedExtension: String,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
): String {
    val expectedBytes = item.expectedBytes?.takeIf { it > 0L }
    var retriedWithoutRange = false
    while (true) {
        val storedMetadata = prepareStoredPartial(
            partialFile = partialFile,
            requestedRepresentationKey = requestedRepresentationKey,
            requestedExtension = requestedExtension,
        )
        val storedValidator = storedMetadata?.validator
        val storedAuthoritativeTotal = storedMetadata?.authoritativeTotalBytes
        val requestedOffset = partialFile.length()
        if (
            isTrustedCompletePartial(
                partialBytes = requestedOffset,
                authoritativeTotalBytes = storedAuthoritativeTotal,
            )
        ) {
            onProgress(requestedOffset, storedAuthoritativeTotal)
            return checkNotNull(storedMetadata).fileExtension
        }

        val connection = openDownloadConnection(
            url = item.url,
            requestedOffset = requestedOffset,
            validator = storedValidator,
        )
        try {
            val responseCode = connection.responseCode
            val contentLength = connection.contentLengthLong.takeIf { it >= 0L }
            val decision = decideResumableDownload(
                requestedOffset = requestedOffset,
                responseCode = responseCode,
                contentRange = connection.getHeaderField("Content-Range"),
                contentLength = contentLength,
                storedAuthoritativeTotalBytes = storedAuthoritativeTotal,
            )
            val responseEtag = connection.getHeaderField("ETag")
            val responseLastModified = connection.getHeaderField("Last-Modified")
            val retryReason = when {
                decision is ResumableDownloadDecision.RetryWithoutRange -> decision.reason
                decision is ResumableDownloadDecision.Append &&
                    storedValidator != null &&
                    hasResumableEntityValidatorConflict(
                        storedValidator = storedValidator,
                        responseEtag = responseEtag,
                        responseLastModified = responseLastModified,
                    ) -> "HTTP 206 entity validator changed while resuming"
                else -> null
            }
            if (retryReason != null) {
                resetPartialDownload(partialFile)
                if (retriedWithoutRange) {
                    System.err.println("Download stopped: $retryReason; mismatch remained after one retry without Range")
                    error(strings.downloadResponseInvalid)
                }
                retriedWithoutRange = true
                continue
            }

            val (initialBytes, authoritativeTotalBytes, append) = when (decision) {
                is ResumableDownloadDecision.Append ->
                    DownloadWritePlan(decision.offset, decision.totalBytes, append = true)
                is ResumableDownloadDecision.Restart -> {
                    resetPartialDownload(partialFile)
                    DownloadWritePlan(
                        initialBytes = 0L,
                        totalBytes = decision.totalBytes,
                        append = false,
                    )
                }
                is ResumableDownloadDecision.Reject -> {
                    // The reason is for the log; the screen says what went wrong in its language.
                    System.err.println("Download rejected: ${decision.reason}")
                    error(
                        when {
                            responseCode != 200 && responseCode != 206 -> strings.httpStatus(responseCode)
                            responseCode == 200 -> strings.downloadEmptyNotSaved
                            else -> strings.downloadResponseInvalid
                        },
                    )
                }
                is ResumableDownloadDecision.RetryWithoutRange -> error("Unreachable retry decision")
            }

            val responseValidator = selectResumableEntityValidator(
                etag = responseEtag,
                lastModified = responseLastModified,
            )
            val validatorToPersist = if (append) {
                storedValidator ?: responseValidator
            } else {
                responseValidator
            }
            val fileExtension = requestedExtension
            persistResumableMetadata(
                partialFile = partialFile,
                metadata = ResumableDownloadMetadata(
                    validator = validatorToPersist,
                    authoritativeTotalBytes = authoritativeTotalBytes,
                    representationKey = requestedRepresentationKey,
                    fileExtension = fileExtension,
                ),
            )

            connection.inputStream.use { input ->
                FileOutputStream(partialFile, append).use { output ->
                    copyWithProgress(
                        input = input,
                        output = output,
                        initialBytes = initialBytes,
                        totalBytes = authoritativeTotalBytes ?: expectedBytes,
                        onProgress = onProgress,
                    )
                }
            }

            val finalBytes = partialFile.length()
            check(finalBytes > 0L) { strings.downloadEmptyNotSaved }
            if (authoritativeTotalBytes != null && finalBytes != authoritativeTotalBytes) {
                error(
                    strings.downloadIncomplete(finalBytes, authoritativeTotalBytes),
                )
            }
            if (authoritativeTotalBytes == null) {
                persistResumableMetadata(
                    partialFile = partialFile,
                    metadata = ResumableDownloadMetadata(
                        validator = validatorToPersist,
                        authoritativeTotalBytes = finalBytes,
                        representationKey = requestedRepresentationKey,
                        fileExtension = fileExtension,
                    ),
                )
                onProgress(finalBytes, finalBytes)
            }
            return fileExtension
        } finally {
            connection.disconnect()
        }
    }
}

private fun openDownloadConnection(
    url: String,
    requestedOffset: Long,
    validator: ResumableEntityValidator?,
): HttpURLConnection {
    val connection = URI(url).toURL().openConnection() as? HttpURLConnection
        ?: error(strings.downloadUrlNotHttp)
    connection.connectTimeout = 15_000
    connection.readTimeout = 30_000
    connection.instanceFollowRedirects = true
    if (requestedOffset > 0L) {
        checkNotNull(validator) { "A partial download cannot resume without an entity validator" }
        connection.setRequestProperty("Range", "bytes=$requestedOffset-")
        connection.setRequestProperty("If-Range", validator.value)
    }
    return connection
}

private fun prepareStoredPartial(
    partialFile: File,
    requestedRepresentationKey: String,
    requestedExtension: String,
): ResumableDownloadMetadata? {
    val metadata = readResumableMetadata(partialFile)
    if (
        shouldResetStoredPartial(
            partialBytes = partialFile.length(),
            metadata = metadata,
        ) || shouldResetStoredPartialForRepresentation(
            metadata = metadata,
            requestedRepresentationKey = requestedRepresentationKey,
            requestedExtension = requestedExtension,
        )
    ) {
        resetPartialDownload(partialFile)
        return null
    }
    if (partialFile.length() == 0L) {
        deleteResumableMetadata(partialFile, requireSuccess = true)
        return null
    }
    return metadata
}

private fun readResumableMetadata(partialFile: File): ResumableDownloadMetadata? {
    val metadataFile = resumableMetadataFile(partialFile)
    if (!metadataFile.isFile) return null
    return decodeResumableDownloadMetadata(metadataFile.readText())
}

private fun persistResumableMetadata(
    partialFile: File,
    metadata: ResumableDownloadMetadata,
) {
    if (metadata.validator == null && metadata.authoritativeTotalBytes == null) {
        deleteResumableMetadata(partialFile, requireSuccess = true)
        return
    }

    val target = resumableMetadataFile(partialFile)
    val temporary = temporaryResumableMetadataFile(partialFile)
    val bytes = encodeResumableDownloadMetadata(metadata).encodeToByteArray()
    FileOutputStream(temporary, false).use { output ->
        output.write(bytes)
        output.fd.sync()
    }
    try {
        Os.rename(temporary.path, target.path)
    } catch (failure: Throwable) {
        temporary.delete()
        throw IllegalStateException(strings.partialDownloadInfoSaveFailed, failure)
    }
}

private fun resetPartialDownload(partialFile: File) {
    FileOutputStream(partialFile, false).use { output -> output.fd.sync() }
    deleteResumableMetadata(partialFile, requireSuccess = true)
}

private fun deleteResumableMetadata(partialFile: File, requireSuccess: Boolean) {
    listOf(
        resumableMetadataFile(partialFile),
        temporaryResumableMetadataFile(partialFile),
    ).forEach { file ->
        val deleted = !file.exists() || file.delete()
        if (requireSuccess) check(deleted) { strings.partialDownloadInfoDeleteFailed }
    }
}

private fun deletePartialArtifacts(partialFile: File) {
    deleteFileOrThrow(partialFile, strings.unfinishedAudioDeleteFailed)
    deleteResumableMetadata(partialFile, requireSuccess = true)
}

private fun resumableMetadataFile(partialFile: File): File =
    File("${partialFile.path}$RESUME_METADATA_SUFFIX")

private fun temporaryResumableMetadataFile(partialFile: File): File =
    File("${partialFile.path}$RESUME_METADATA_TEMP_SUFFIX")

private suspend fun publishViaMediaStore(
    context: Context,
    songId: Long,
    partialFile: File,
    fileName: String,
): DownloadedSongFile {
    val resolver = context.contentResolver
    deleteStalePendingMediaRows(context, songId)
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
        put(MediaStore.MediaColumns.MIME_TYPE, mimeTypeFromFileName(fileName))
        put(MediaStore.MediaColumns.RELATIVE_PATH, DOWNLOAD_RELATIVE_PATH)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: error(strings.downloadFileCreateFailed)

    try {
        // MediaStore gives the row another name ("123 (1).mp3") when a file it does not show this
        // app (one saved by an earlier install) already holds the name. Under that name the song
        // would never be found again: scans, lookups and deletes all go by <songId>.<extension>.
        check(mediaStoreDisplayName(context, uri) == fileName) { strings.downloadNameTaken(fileName) }
        resolver.openOutputStream(uri, "w")?.use { output ->
            partialFile.inputStream().use { input -> copyStream(input, output) }
        } ?: error(strings.downloadFileWriteFailed)

        ContentValues().apply {
            put(MediaStore.MediaColumns.IS_PENDING, 0)
        }.also { completedValues ->
            check(resolver.update(uri, completedValues, null, null) == 1) {
                strings.downloadFileFinishSaveFailed
            }
        }
        deletePartialArtifacts(partialFile)
        return DownloadedSongFile(fileName = fileName, uri = uri.toString())
    } catch (t: Throwable) {
        runCatching {
            check(resolver.delete(uri, null, null) == 1) {
                strings.mediaLibraryPendingCleanupFailed
            }
        }.exceptionOrNull()?.let(t::addSuppressed)
        throw t
    }
}

private suspend fun publishLegacyFile(
    partialFile: File,
    fileName: String,
): DownloadedSongFile {
    val dir = Environment.getExternalStoragePublicDirectory(
        Environment.DIRECTORY_DOWNLOADS + "/$DOWNLOAD_SUBDIR",
    )
    if (!dir.exists() && !dir.mkdirs()) error(strings.downloadFolderCreateFailed)

    val target = File(dir, fileName)
    // An empty file under the song's name is a failed earlier write, not the song: replace it.
    if (isAndroidRegularFile(target) && target.length() > 0L) {
        deletePartialArtifacts(partialFile)
        return DownloadedSongFile(fileName = fileName, uri = target.toURI().toString())
    }
    if (target.exists() && !isAndroidRegularFile(target)) error(strings.downloadNameTaken(fileName))
    val publishingFile = File.createTempFile(".$fileName.", ".publishing", dir)
    var targetCommitted = false

    try {
        FileOutputStream(publishingFile, false).use { output ->
            partialFile.inputStream().use { input -> copyStream(input, output) }
            output.fd.sync()
        }
        if (!publishingFile.renameTo(target)) error(strings.downloadFileSaveFailed)
        targetCommitted = true
        deletePartialArtifacts(partialFile)
        return DownloadedSongFile(fileName = fileName, uri = target.toURI().toString())
    } catch (t: Throwable) {
        runCatching {
            if (targetCommitted) {
                deleteFileOrThrow(target, strings.downloadFileRollbackFailed)
            } else {
                deleteFileOrThrow(publishingFile, strings.unsavedDownloadCleanupFailed)
            }
        }.exceptionOrNull()?.let(t::addSuppressed)
        throw t
    }
}

private fun deleteStalePendingMediaRows(context: Context, songId: Long) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND " +
        "${MediaStore.MediaColumns.RELATIVE_PATH} = ? AND " +
        "${MediaStore.MediaColumns.IS_PENDING} = 1"
    val selectionArgs = arrayOf("$songId.%", DOWNLOAD_RELATIVE_PATH)
    val projection = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
    // MediaStore leaves pending rows out of every query unless asked to include them, even for
    // the app that owns them, so without this the stale rows were never found.
    val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        context.contentResolver.query(
            collection,
            projection,
            Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            },
            null,
        )
    } else {
        @Suppress("DEPRECATION")
        context.contentResolver.query(
            MediaStore.setIncludePending(collection),
            projection,
            selection,
            selectionArgs,
            null,
        )
    } ?: error("MediaStore pending query returned no cursor")
    val pendingUris = cursor.use {
        val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
        val nameIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        buildList<Uri> {
            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIndex) ?: continue
                if (managedAudioSongId(name) != songId) continue
                add(ContentUris.withAppendedId(collection, cursor.getLong(idIndex)))
            }
        }
    }
    pendingUris.forEach { uri ->
        check(context.contentResolver.delete(uri, null, null) == 1) {
            strings.mediaLibraryStaleCleanupFailed
        }
    }
}

private suspend fun copyWithProgress(
    input: InputStream,
    output: OutputStream,
    initialBytes: Long,
    totalBytes: Long?,
    onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    var downloadedBytes = initialBytes
    var reportedBytes = initialBytes
    onProgress(downloadedBytes, totalBytes)
    while (true) {
        coroutineContext.ensureActive()
        val read = input.read(buffer)
        if (read < 0) break
        output.write(buffer, 0, read)
        downloadedBytes += read
        // Every 8 KiB read replaced the task list, and each replacement redrew the Downloads page
        // and the service's notification: hundreds of times a second on a fast connection.
        if (downloadedBytes - reportedBytes >= PROGRESS_REPORT_BYTES) {
            onProgress(downloadedBytes, totalBytes)
            reportedBytes = downloadedBytes
        }
    }
    if (downloadedBytes != reportedBytes) onProgress(downloadedBytes, totalBytes)
    output.flush()
}

/** How much is read between two progress reports. */
private const val PROGRESS_REPORT_BYTES = 256L * 1024L

private suspend fun copyStream(input: InputStream, output: OutputStream) {
    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
    while (true) {
        coroutineContext.ensureActive()
        val read = input.read(buffer)
        if (read < 0) break
        output.write(buffer, 0, read)
    }
    output.flush()
}

private fun partialDownloadFile(
    context: Context,
    item: DownloadRequestItem,
): File {
    val directory = File(context.filesDir, PARTIAL_DOWNLOAD_DIRECTORY)
    check(directory.isDirectory || directory.mkdirs()) { strings.partialDownloadFolderCreateFailed }

    val partialFile = File(directory, resumablePartialFileName(item.id, item.resumeKey))
    val retainedNames = setOf(
        partialFile.name,
        resumableMetadataFile(partialFile).name,
    )
    checkNotNull(directory.listFiles()) { strings.partialDownloadFolderUnreadable }
        .asSequence()
        .filter(File::isFile)
        .filter {
            it.name !in retainedNames && isPartialArtifactForSong(it, item.id)
        }
        .forEach { file -> deleteFileOrThrow(file, strings.oldPartialDownloadDeleteFailed) }
    return partialFile
}

private fun deletePartialDownloads(context: Context, songId: Long) {
    val directory = File(context.filesDir, PARTIAL_DOWNLOAD_DIRECTORY)
    if (!directory.exists()) return
    checkNotNull(directory.listFiles()) { strings.partialDownloadFolderUnreadable }
        .asSequence()
        .filter(File::isFile)
        .filter { isPartialArtifactForSong(it, songId) }
        .forEach { file -> deleteFileOrThrow(file, strings.partialDownloadDeleteFailed) }
}

private fun deleteFileOrThrow(file: File, message: String) {
    val deleted = !file.exists() || file.delete()
    check(deleted || !file.exists()) { message }
}

private fun isPartialArtifactForSong(file: File, songId: Long): Boolean =
    file.name.startsWith("$songId.") &&
        (
            file.name.endsWith(".part") ||
                file.name.endsWith(RESUME_METADATA_SUFFIX) ||
                file.name.endsWith(RESUME_METADATA_TEMP_SUFFIX)
        )

private data class DownloadWritePlan(
    val initialBytes: Long,
    val totalBytes: Long?,
    val append: Boolean,
)

private fun mimeTypeFromFileName(fileName: String): String = when (fileName.substringAfterLast('.').lowercase()) {
    "flac" -> "audio/flac"
    "m4a" -> "audio/mp4"
    "aac" -> "audio/aac"
    "wav" -> "audio/wav"
    "ogg" -> "audio/ogg"
    "opus" -> "audio/opus"
    else -> "audio/mpeg"
}

/** The name MediaStore actually gave [uri]'s row, which can differ from the one asked for. */
internal fun mediaStoreDisplayName(context: Context, uri: Uri): String? =
    context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
        ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

private const val PARTIAL_DOWNLOAD_DIRECTORY = "song-download-parts"
private const val RESUME_METADATA_SUFFIX = ".validator"
private const val RESUME_METADATA_TEMP_SUFFIX = ".validator.tmp"
