@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.leejlredstar.redefinencm.kmp.util

import platform.Foundation.NSApplicationSupportDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSUUID
import platform.Foundation.NSUserDomainMask
import platform.posix.rename

/** The session description identifies an attempt, not merely a destination. */
internal data class IosDownloadOwner(val fileName: String, val token: String) {
    val songId: Long get() = checkNotNull(managedAudioSongId(fileName))
    val description: String get() = "v1:$fileName:$token"

    companion object {
        private val tokenPattern = Regex("[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        fun create(fileName: String): IosDownloadOwner {
            require(managedAudioSongId(fileName) != null)
            return IosDownloadOwner(fileName, NSUUID.UUID().UUIDString)
        }

        fun parse(description: String?): IosDownloadOwner? {
            val fields = description?.split(':', limit = 4) ?: return null
            if (fields.size != 3 || fields[0] != "v1" || managedAudioSongId(fields[1]) == null ||
                !tokenPattern.matches(fields[2])) return null
            return IosDownloadOwner(fields[1], fields[2])
        }
    }
}

/** One private durable record per song. All methods are called under the coordinator lock. */
internal class IosDownloadOwnership(private val directory: () -> String) {
    private val manager get() = NSFileManager.defaultManager

    fun claim(owner: IosDownloadOwner) {
        val dir = directory()
        if (!manager.fileExistsAtPath(dir)) {
            check(manager.createDirectoryAtPath(dir, withIntermediateDirectories = true, attributes = null, error = null))
        }
        val staging = "$dir/.${owner.token}.pending"
        try {
            writeIosAsset(staging, owner.description.encodeToByteArray())
            check(rename(staging, "$dir/${owner.songId}") == 0) { "Could not save iOS download owner" }
        } finally {
            manager.removeItemAtPath(staging, error = null)
        }
    }

    fun owns(owner: IosDownloadOwner): Boolean = runCatching {
        readIosAsset(path(owner.songId), maxBytes = 128).decodeToString() == owner.description
    }.getOrDefault(false)

    fun retire(owner: IosDownloadOwner) {
        if (owns(owner)) discard(owner.songId)
    }

    fun discard(songId: Long) {
        val path = path(songId)
        check(!manager.fileExistsAtPath(path) || manager.removeItemAtPath(path, error = null)) {
            "Could not remove iOS download owner"
        }
    }

    private fun path(songId: Long): String = "${directory()}/$songId"
}

internal fun iosDownloadOwnershipDirectory(): String {
    val support = NSSearchPathForDirectoriesInDomains(NSApplicationSupportDirectory, NSUserDomainMask, true)
        .firstOrNull() as? String ?: error("Application Support directory unavailable")
    return "$support/song-download-owners"
}
