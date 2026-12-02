package com.leejlredstar.redefinencm.kmp.data.db

import android.database.Cursor
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import com.leejlredstar.redefinencm.kmp.data.local.LocalLibraryStore
import com.leejlredstar.redefinencm.kmp.util.StartupNotice
import com.leejlredstar.redefinencm.kmp.util.StartupNotices
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Preserve the main file and its journals; never call the framework's deleting handler. */
internal open class SetAsideOnCorruption : AndroidSqliteDriver.Callback(AppDatabase.Schema) {
    private val isolationLock = Any()
    @Volatile private var isolationChecked = false
    private var requiresRestart = false

    /** Called before the open helper can touch the original name or replay any sidecar. */
    fun prepareForOpen(database: File) {
        if (isolationChecked) return
        synchronized(isolationLock) {
            if (requiresRestart) throw SQLiteException("Restart required to isolate the damaged database")
            finishIsolation(database)
            isolationChecked = true
        }
    }

    override fun onCorruption(db: SupportSQLiteDatabase) {
        val path = db.path ?: return
        if (path == ":memory:") return
        synchronized(isolationLock) {
            val database = File(path)
            // An active connection may hold the WAL/SHM open, and closing it inside a callback
            // can checkpoint or unlink them. Mark the intent now, fail the operation and move
            // the files on the next process start before SQLite touches any of their paths.
            requiresRestart = requiresRestart || db.isOpen
            isolationChecked = false
            try {
                pendingDatabaseAside(database) ?: reserveDatabaseAside(database, asideStamp())
                    ?: throw SQLiteException("The damaged database is missing")
            } catch (failure: Exception) {
                throw SQLiteException("Could not record database isolation", failure)
            }
            // Do not move any files inside this callback: AOSP and AndroidX may retry internally.
            // The next application-level open finishes isolation before entering either helper.
            throw SQLiteException("Database isolation needed${if (requiresRestart) "; restart required" else ""}")
        }
    }

    override fun onConfigure(db: SupportSQLiteDatabase) {
        super.onConfigure(db)
        val path = db.path ?: return
        synchronized(isolationLock) {
            // AndroidX may retry its underlying open without re-entering our wrapper.
            if (requiresRestart || databaseIsolationMarker(File(path)).exists()) {
                throw SQLiteException("Database isolation is still pending")
            }
        }
    }

    override fun onOpen(db: SupportSQLiteDatabase) {
        super.onOpen(db)
        val path = db.path ?: return
        restoreLibrary(File(path), db)
    }

    private fun finishIsolation(database: File) {
        val aside = pendingDatabaseAside(database) ?: return
        moveDatabaseAside(database, aside)
        val restore = restoreMarker(database)
        // Do not discard an already pending salvage attempt for an earlier backup. Both SQLite
        // snapshots remain available for manual recovery if they cannot be merged automatically.
        if (!restore.exists()) writeDatabaseMarker(restore, aside.name)
        requireDatabaseMove(databaseIsolationMarker(database).delete(), "Could not finish database isolation")
        StartupNotices.post(StartupNotice.DatabaseSetAside)
    }

    private fun restoreLibrary(database: File, db: SupportSQLiteDatabase) {
        val marker = restoreMarker(database)
        val aside = readDatabaseAside(database, marker) ?: return
        val existing = readLibraryRow { db.query(it) }
        if (existing != null) {
            // A restart between commit and marker removal, or a library the user has since
            // created. Never overwrite an existing row with an older backup.
            if (isReadableLibrary(existing)) marker.delete()
            return
        }
        val library = try {
            readBackupLibrary(aside)
        } catch (failure: Exception) {
            System.err.println("Local library salvage will retry: ${failure::class.simpleName}")
            return
        }
        if (library == null) {
            // A successful read that found no user-owned row needs no retry.
            marker.delete()
            return
        }
        if (!isReadableLibrary(library)) return
        // A transient write/read failure must not expose an empty library after a successful
        // salvage read. Keep the marker and let a subsequent open retry the copy.
        db.execSQL("INSERT OR IGNORE INTO LocalLibrary(singleton, json) VALUES (0, ?)", arrayOf<Any>(library))
        val copied = readLibraryRow { db.query(it) }
        if (copied != library) throw SQLiteException("Could not verify the restored local library")
        marker.delete()
        StartupNotices.post(StartupNotice.LocalLibraryRestored)
    }
}

private const val LibrarySource = "FROM LocalLibrary WHERE singleton = 0"
private const val RecoveryChunkBytes = 128 * 1024

private fun asideStamp(): String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

private fun restoreMarker(database: File) = File(database.parentFile, database.name + ".restore")

private fun readBackupLibrary(aside: File): String? {
    // SQLite needs a writable snapshot to rebuild WAL's index or replay a hot journal. It may
    // checkpoint on close too: never open the preserved database directly, not even read-only.
    val working = File.createTempFile("salvage-", ".db", aside.parentFile)
    val sidecars = listOf("-journal", "-wal")
    try {
        aside.copyTo(working, overwrite = true)
        for (suffix in sidecars) {
            val side = File(aside.parentFile, aside.name + suffix)
            if (side.isFile) side.copyTo(File(working.parentFile, working.name + suffix))
        }
        return SQLiteDatabase.openDatabase(working.path, null, SQLiteDatabase.OPEN_READWRITE,
            DatabaseErrorHandler { throw SQLiteException("Database backup is unreadable") }).use { db ->
            readLibraryRow { db.rawQuery(it, null) }
        }
    } finally {
        // The SHM index in this copy is generated by SQLite; the archived one is left untouched.
        for (suffix in sidecars + "-shm") File(working.parentFile, working.name + suffix).delete()
        working.delete()
    }
}

/** SQLite returns UTF-8 byte slices smaller than even the default CursorWindow. */
private fun readLibraryRow(query: (String) -> Cursor): String? {
    val size = query("SELECT length(CAST(json AS BLOB)) $LibrarySource").use { cursor ->
        if (!cursor.moveToFirst()) return null
        cursor.getLong(0)
    }
    require(size in 0..CursorWindowBytes) { "Local library exceeds the recovery byte budget" }
    val bytes = ByteArray(size.toInt())
    var offset = 0
    while (offset < bytes.size) {
        val count = minOf(RecoveryChunkBytes, bytes.size - offset)
        val chunk = query("SELECT substr(CAST(json AS BLOB), ${offset + 1}, $count) $LibrarySource").use { cursor ->
            if (!cursor.moveToFirst()) throw SQLiteException("Local library changed during recovery")
            cursor.getBlob(0)
        }
        if (chunk.size != count) throw SQLiteException("Local library changed during recovery")
        chunk.copyInto(bytes, offset)
        offset += count
    }
    return bytes.decodeToString(throwOnInvalidSequence = true)
}

private fun isReadableLibrary(json: String): Boolean = runCatching {
    LocalLibraryStore.decodeLibrary(json)
}.isSuccess
