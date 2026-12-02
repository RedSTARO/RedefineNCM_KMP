package com.leejlredstar.redefinencm.kmp.data.db

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

private val sidecars = listOf("-journal", "-wal", "-shm")

/** Desktop's explicit start-over action. No part of the old database is deleted. */
fun putDatabaseAside(databaseFile: File, stamp: String): File? = runCatching {
    val aside = pendingDatabaseAside(databaseFile) ?: reserveDatabaseAside(databaseFile, stamp)
        ?: return null
    moveDatabaseAside(databaseFile, aside)
    requireDatabaseMove(databaseIsolationMarker(databaseFile).delete(), "Could not finish database isolation")
    aside
}.getOrNull()

/** Complete an interrupted desktop start-over before SQLite can see a partial file set. */
internal fun finishDesktopDatabaseIsolation(database: File) {
    val aside = pendingDatabaseAside(database) ?: return
    moveDatabaseAside(database, aside)
    requireDatabaseMove(databaseIsolationMarker(database).delete(), "Could not finish database isolation")
}

internal fun databaseIsolationMarker(database: File) = File(database.parentFile, database.name + ".isolate")

internal fun pendingDatabaseAside(database: File): File? = readDatabaseAside(database, databaseIsolationMarker(database))

internal fun readDatabaseAside(database: File, marker: File): File? {
    if (!marker.exists()) return null
    requireDatabaseMove(marker.isFile && marker.length() in 1..512, "Invalid database isolation marker")
    val name = marker.readText().trim()
    val pattern = Regex(Regex.escape(database.name) + "\\.\\d{8}-\\d{6}(?:-\\d+)?\\.bak")
    requireDatabaseMove(pattern.matches(name), "Invalid database isolation marker")
    return File(database.parentFile, name)
}

/** Durably remember the chosen sibling before moving the first SQLite file. */
internal fun reserveDatabaseAside(database: File, stamp: String): File? {
    if (!database.exists()) return null
    requireDatabaseMove(database.isFile, "The damaged database is not a file")
    val marker = databaseIsolationMarker(database)
    requireDatabaseMove(!marker.exists(), "A database isolation is already pending")
    val aside = generateSequence(0) { it + 1 }
        .map { attempt -> if (attempt == 0) ".$stamp.bak" else ".$stamp-$attempt.bak" }
        .map { suffix -> File(database.parentFile, database.name + suffix) }
        .first { candidate -> !candidate.exists() && sidecars.none { sidecar(candidate, it).exists() } }
    writeDatabaseMarker(marker, aside.name)
    return aside
}

internal fun writeDatabaseMarker(marker: File, asideName: String) {
    val temporary = File.createTempFile("db-isolation-", ".tmp", marker.parentFile)
    try {
        FileOutputStream(temporary).use { stream ->
            stream.write(asideName.toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        requireDatabaseMove(temporary.renameTo(marker), "Could not record pending database isolation")
    } finally {
        // Only this invocation's temporary file, never a SQLite file.
        if (temporary.exists()) temporary.delete()
    }
}

/**
 * Move sidecars first, main file last. A crash between moves is resumable from the marker; do not
 * allow an open until all three original sidecar names are free. Conflicting copies are never
 * overwritten or deleted. Callers serialize moves for a database (one owning app process).
 */
internal fun moveDatabaseAside(database: File, aside: File) {
    requireDatabaseMove(database.isFile || aside.isFile, "The damaged database is missing")
    for (suffix in sidecars + "") {
        val original = sidecar(database, suffix)
        val target = sidecar(aside, suffix)
        if (!original.exists()) continue
        requireDatabaseMove(original.isFile && !target.exists() && original.renameTo(target),
            "Could not put aside the damaged database${if (suffix.isEmpty()) "" else " ($suffix)"}")
    }
}

private fun sidecar(file: File, suffix: String) = File(file.parentFile, file.name + suffix)

internal fun requireDatabaseMove(success: Boolean, message: String) {
    if (!success) throw IOException(message)
}
