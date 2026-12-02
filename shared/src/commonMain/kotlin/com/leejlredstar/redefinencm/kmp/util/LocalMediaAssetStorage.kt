package com.leejlredstar.redefinencm.kmp.util

enum class LocalLyricFormat {
    TTML,
    YRC,
    LRC,
}

private const val LYRIC_SIDECAR_MARKER = ".lyric."

internal enum class LyricSidecar(val suffix: String, val primaryFormat: LocalLyricFormat? = null) {
    // Inspection prefers TTML, then YRC, then LRC if more than one primary file exists.
    TTML("ttml", LocalLyricFormat.TTML),
    YRC("yrc", LocalLyricFormat.YRC),
    LRC("lrc", LocalLyricFormat.LRC),
    LINE_LRC("line.lrc"),
    TRANSLATION("translation.lrc"),
    ROMANIZATION("romanization.lrc");

    fun fileName(songId: Long): String = "$songId$LYRIC_SIDECAR_MARKER$suffix"
}

data class LocalTextMediaAsset(
    val fileName: String,
    val content: String,
)

data class LocalMediaAssetSnapshot(
    val lyricFormat: LocalLyricFormat? = null,
    val lyricFileName: String? = null,
    val artworkFileName: String? = null,
)

internal fun requireLyricPublishAllowed(canPublish: () -> Boolean) {
    check(canPublish()) { "Lyric source permission was revoked" }
}

/**
 * Stores durable lyrics and artwork associated with downloaded audio.
 *
 * Audio uses `<songId>.<extension>`, while assets deliberately use an extra name segment:
 * `<songId>.lyric.*` and `<songId>.cover.*`. Android keeps artwork in app-specific storage so
 * image-aware gallery scanners cannot publish it as a user photo; other targets keep sidecars
 * beside the audio where their platform storage contract permits it.
 */
expect object LocalMediaAssetStorage {
    suspend fun replaceLyrics(songId: Long, files: List<LocalTextMediaAsset>, canPublish: () -> Boolean = { true })

    suspend fun readLyrics(
        songId: Long,
        fileNames: Set<String>,
        canRead: () -> Boolean = { true },
    ): List<LocalTextMediaAsset>

    suspend fun replaceArtwork(
        songId: Long,
        fileExtension: String,
        mimeType: String,
        bytes: ByteArray,
    ): String

    suspend fun inspect(songId: Long): LocalMediaAssetSnapshot

    /**
     * [inspect] for every id in [songIds] from one listing of the store.
     *
     * Reconciling the download queue with the local library inspects every local song. Doing
     * that one song at a time lists the whole download directory once per song: with a few
     * hundred songs beside a couple of thousand sidecars, that comes to over a million directory
     * entries materialised per sync, several seconds of I/O and half a gigabyte of garbage.
     */
    suspend fun inspectAll(songIds: Collection<Long>): Map<Long, LocalMediaAssetSnapshot>

    suspend fun resolveArtworkUri(songId: Long): String?

    fun releaseArtworkUri(uri: String)

    suspend fun deleteAssets(songId: Long): Boolean
}

internal fun requireLocalMediaSongId(songId: Long) {
    require(songId > 0L) { "songId must be positive" }
}

internal fun validateLocalLyricAssets(
    songId: Long,
    files: List<LocalTextMediaAsset>,
): List<LocalTextMediaAsset> {
    requireLocalMediaSongId(songId)
    require(files.map { it.fileName }.distinct().size == files.size) {
        "Local lyric sidecar file names must be unique"
    }
    files.forEach { file ->
        require(isLocalLyricSidecarFileName(songId, file.fileName)) {
            "Invalid local lyric sidecar file name: ${file.fileName}"
        }
    }
    return files.sortedBy { it.fileName }
}

internal fun validateLocalLyricFileNames(
    songId: Long,
    fileNames: Set<String>,
): Set<String> {
    requireLocalMediaSongId(songId)
    fileNames.forEach { fileName ->
        require(isLocalLyricSidecarFileName(songId, fileName)) {
            "Invalid local lyric sidecar file name: $fileName"
        }
    }
    return fileNames
}

internal fun validateLocalArtworkExtension(
    fileExtension: String,
    mimeType: String,
    bytes: ByteArray,
): String {
    val normalized = fileExtension.trim().lowercase().removePrefix(".")
    require(normalized.matches(Regex("[a-z0-9]{1,12}"))) {
        "Invalid local artwork extension"
    }
    val normalizedMimeType = mimeType.trim().lowercase()
    require(normalizedMimeType.matches(Regex("image/[a-z0-9][a-z0-9.+-]*"))) {
        "Local artwork MIME type must be an image"
    }
    require(bytes.isNotEmpty()) { "Local artwork bytes must not be empty" }
    return normalized
}

internal fun isLocalLyricSidecarFileName(songId: Long, fileName: String): Boolean {
    if (songId <= 0L || fileName != fileName.substringAfterLast('/').substringAfterLast('\\')) {
        return false
    }
    val suffix = fileName.removePrefix("$songId$LYRIC_SIDECAR_MARKER")
    return suffix != fileName && suffix in LOCAL_LYRIC_SUFFIXES
}

internal fun isLocalArtworkSidecarFileName(songId: Long, fileName: String): Boolean {
    if (songId <= 0L || fileName != fileName.substringAfterLast('/').substringAfterLast('\\')) {
        return false
    }
    val extension = fileName.removePrefix("$songId.cover.")
    return extension != fileName &&
        extension.length in 1..12 &&
        extension.matches(LOCAL_ARTWORK_EXTENSION)
}

internal fun isLocalMediaAssetTransactionFileName(songId: Long, fileName: String): Boolean {
    if (songId <= 0L || fileName != fileName.substringAfterLast('/').substringAfterLast('\\')) {
        return false
    }
    val target = localMediaAssetTransactionTarget(fileName) ?: return false
    return isLocalLyricSidecarFileName(songId, target) || isLocalArtworkSidecarFileName(songId, target)
}

internal fun localMediaAssetTransactionTarget(fileName: String): String? {
    if (!fileName.startsWith('.') || fileName.length > 256) return null
    val suffix = fileName.substringAfterLast('.')
    if (suffix != "asset-pending" && suffix != "asset-backup") return null
    val beforeSuffix = fileName.substringBeforeLast('.')
    if (!LOCAL_ASSET_TRANSACTION_ID.matches(beforeSuffix.substringAfterLast('.'))) return null
    val target = beforeSuffix.substringBeforeLast('.').drop(1)
    val songId = leadingLocalMediaSongId(target) ?: return null
    return target.takeIf { isLocalLyricSidecarFileName(songId, it) || isLocalArtworkSidecarFileName(songId, it) }
}

internal fun localArtworkFileName(songId: Long, extension: String): String =
    "$songId.cover.$extension"

internal fun localMediaAssetSnapshot(
    songId: Long,
    fileNames: Iterable<String>,
): LocalMediaAssetSnapshot {
    requireLocalMediaSongId(songId)
    val names = fileNames.toSet()
    val primaryLyric = LyricSidecar.entries.firstNotNullOfOrNull { sidecar ->
        val format = sidecar.primaryFormat ?: return@firstNotNullOfOrNull null
        val name = sidecar.fileName(songId)
        if (name in names) format to name else null
    }
    val artwork = names.asSequence()
        .filter { isLocalArtworkSidecarFileName(songId, it) }
        .minOrNull()
    return LocalMediaAssetSnapshot(
        lyricFormat = primaryLyric?.first,
        lyricFileName = primaryLyric?.second,
        artworkFileName = artwork,
    )
}

/**
 * [localMediaAssetSnapshot] for every id in [songIds] against one listing.
 *
 * Every sidecar name starts with its song id, so the listing is bucketed by that leading
 * segment once and each song only looks at its own names. N songs cost O(N + files) here
 * instead of the O(N × files) of N separate calls. Ids without files map to an empty snapshot.
 */
internal fun localMediaAssetSnapshots(
    songIds: Collection<Long>,
    fileNames: Iterable<String>,
): Map<Long, LocalMediaAssetSnapshot> {
    songIds.forEach(::requireLocalMediaSongId)
    val namesBySong = HashMap<Long, MutableList<String>>()
    for (fileName in fileNames) {
        val songId = leadingLocalMediaSongId(fileName) ?: continue
        namesBySong.getOrPut(songId) { ArrayList(2) } += fileName
    }
    return songIds.associateWith { songId ->
        localMediaAssetSnapshot(songId, namesBySong[songId].orEmpty())
    }
}

/** The `<songId>` segment a sidecar or audio file name starts with, or null for other names. */
internal fun leadingLocalMediaSongId(fileName: String): Long? {
    val dot = fileName.indexOf('.')
    if (dot <= 0) return null
    return fileName.substring(0, dot).toLongOrNull()?.takeIf { it > 0L }
}

private val LOCAL_LYRIC_SUFFIXES = LyricSidecar.entries.map { it.suffix }.toSet()
private val LOCAL_ARTWORK_EXTENSION = Regex("[A-Za-z0-9]+")
private val LOCAL_ASSET_TRANSACTION_ID = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
