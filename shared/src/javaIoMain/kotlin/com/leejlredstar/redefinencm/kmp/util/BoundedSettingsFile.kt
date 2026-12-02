package com.leejlredstar.redefinencm.kmp.util

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** Bound the actual stream, not just filesystem metadata that can change after the check. */
internal fun InputStream.readSettingsJson(limit: Int = MAX_SETTINGS_BACKUP_BYTES): String {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    var remaining = limit
    while (true) {
        val count = read(buffer, 0, minOf(buffer.size, remaining + 1))
        if (count < 0) return bytes.toByteArray().decodeToString(throwOnInvalidSequence = true)
        require(count <= remaining) { "Settings backup exceeds byte limit" }
        bytes.write(buffer, 0, count)
        remaining -= count
    }
}

internal fun String.encodeSettingsJson(): ByteArray {
    require(length <= MAX_SETTINGS_BACKUP_BYTES) { "Settings backup exceeds byte limit" }
    return encodeToByteArray().also {
        require(it.size <= MAX_SETTINGS_BACKUP_BYTES) { "Settings backup exceeds byte limit" }
    }
}
