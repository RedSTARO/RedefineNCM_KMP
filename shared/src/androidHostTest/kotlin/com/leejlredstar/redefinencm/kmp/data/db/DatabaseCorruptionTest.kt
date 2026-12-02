package com.leejlredstar.redefinencm.kmp.data.db

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.sqlite.db.SupportSQLiteDatabase
import com.leejlredstar.redefinencm.kmp.data.local.LocalLibraryDocument
import com.leejlredstar.redefinencm.kmp.data.local.LocalLibraryStore
import com.leejlredstar.redefinencm.kmp.data.local.LocalPlaylist
import com.leejlredstar.redefinencm.kmp.data.local.LocalTrack
import com.leejlredstar.redefinencm.kmp.util.StartupNotice
import com.leejlredstar.redefinencm.kmp.util.StartupNotices
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DatabaseCorruptionTest {
    private val context = RuntimeEnvironment.getApplication()
    private val name = "corruption-test.db"
    private val path = context.getDatabasePath(name)
    private val restore = path.resolveSibling("$name.restore")
    private val isolated = path.resolveSibling("$name.20261201-121000.bak")

    @AfterTest
    fun cleanUp() {
        StartupNotice.entries.forEach(StartupNotices::consume)
    }

    @Test
    fun activeCorruptionPreservesDatabaseAndNextDriverRestoresLargeLocalLibrary() {
        val tracks = List(16_000) { i -> LocalTrack("ncm", (i + 1).toString(), "Synthetic Track $i 🧪", "Synthetic Artist") }
        val document = LocalLibraryDocument(listOf(LocalPlaylist("large-library", "Synthetic Playlist", tracks = tracks)))
        val library = LocalLibraryStore.LibraryJson.encodeToString(LocalLibraryDocument.serializer(), document)
        assertTrue(library.encodeToByteArray().size > 2 * 1024 * 1024)
        assertEquals(document, LocalLibraryStore.decodeLibrary(library))
        var opened: SupportSQLiteDatabase? = null
        val callback = object : SetAsideOnCorruption() {
            override fun onOpen(db: SupportSQLiteDatabase) {
                super.onOpen(db)
                opened = db
            }
        }
        createAndroidDatabaseDriver(context, name, callback).use { first ->
            AppDatabase(first).localLibraryQueries.upsert(library)
            // Inject the error handler at query time; it must not close/checkpoint/delete.
            assertFailsWith<SQLiteException> { callback.onCorruption(checkNotNull(opened)) }
            assertTrue(path.isFile)
            assertTrue(databaseIsolationMarker(path).isFile)
            assertTrue(checkNotNull(opened).isOpen)
            assertFailsWith<SQLiteException> { AppDatabase(first).localLibraryQueries.select().executeAsOne() }
        }
        SetAsideOnCorruption().prepareForOpen(path)
        val aside = path.parentFile!!.listFiles()!!.single { it.name.startsWith("$name.") && it.name.endsWith(".bak") }
        assertTrue(aside.length() > 0L)
        // Inspect a fixture copy so the assertion cannot repair/checkpoint the real backup.
        val control = path.resolveSibling("control.db")
        aside.copyTo(control)
        for (suffix in listOf("-wal", "-shm", "-journal")) {
            val source = aside.resolveSibling("${aside.name}$suffix")
            if (source.isFile) source.copyTo(control.resolveSibling("${control.name}$suffix"))
        }
        SQLiteDatabase.openDatabase(control.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("SELECT length(CAST(json AS BLOB)) FROM LocalLibrary", null).use { cursor ->
                assertTrue(cursor.moveToFirst(), "the preserved source must contain a library row")
                assertEquals(library.encodeToByteArray().size, cursor.getInt(0))
            }
        }
        createAndroidDatabaseDriver(context, name).use { second ->
            assertEquals(library, AppDatabase(second).localLibraryQueries.select().executeAsOne())
        }
        assertTrue(StartupNotice.DatabaseSetAside in StartupNotices.notices.value)
        assertTrue(StartupNotice.LocalLibraryRestored in StartupNotices.notices.value)
        assertFalse(databaseIsolationMarker(path).exists())
        assertFalse(restore.exists())
    }

    @Test
    fun interruptedSidecarMoveBlocksOpenWithoutDeletingEitherCopyAndResumes() {
        createAndroidDatabaseDriver(context, name).use { AppDatabase(it).localLibraryQueries.upsert(libraryJson("keep")) }
        writeDatabaseMarker(databaseIsolationMarker(path), isolated.name)
        val movedWal = isolated.resolveSibling("${isolated.name}-wal")
        // Synthetic file-operation fault: a directory blocks the destination. Do not let these
        // fixtures enter SQLite; they stand in for an interrupted move and a still-original WAL.
        assertTrue(movedWal.mkdir())
        val originalWal = path.resolveSibling("$name-wal").apply { writeText("pending frames") }
        val movedJournal = isolated.resolveSibling("${isolated.name}-journal").apply { writeText("old journal") }
        val callback = SetAsideOnCorruption()
        assertFailsWith<Exception> { callback.prepareForOpen(path) }
        assertEquals("pending frames", originalWal.readText())
        assertEquals("old journal", movedJournal.readText())
        assertTrue(path.isFile)
        assertFalse(restore.exists())
        assertTrue(movedWal.delete())
        SetAsideOnCorruption().prepareForOpen(path)
        assertEquals("pending frames", movedWal.readText())
        assertEquals("old journal", movedJournal.readText())
        assertTrue(isolated.isFile)
        assertFalse(path.exists())
        assertFalse(originalWal.exists())
        assertEquals(isolated.name, restore.readText())
    }

    @Test
    fun isolatedBackupRecoversLibraryThatOnlyExistsInTheWal() {
        createAndroidDatabaseDriver(context, name).use {
            AppDatabase(it).localLibraryQueries.upsert(libraryJson("checkpointed"))
        }
        val snapshot = path.resolveSibling("snapshot.db")
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use { live ->
            assertTrue(live.enableWriteAheadLogging())
            live.rawQuery("PRAGMA wal_autocheckpoint=0", null).use { it.moveToFirst() }
            live.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { it.moveToFirst() }
            live.execSQL("UPDATE LocalLibrary SET json = ? WHERE singleton = 0", arrayOf<Any>(libraryJson("only in WAL")))
            path.copyTo(snapshot)
            for (suffix in listOf("-wal", "-shm")) {
                path.resolveSibling("$name$suffix").copyTo(snapshot.resolveSibling("${snapshot.name}$suffix"))
            }
        }
        // The snapshot simulates files left by an unexpected process stop. Main file bytes
        // alone must still have the old row; the restored row therefore proves real WAL replay.
        val baseOnly = path.resolveSibling("without-wal.db")
        snapshot.copyTo(baseOnly)
        SQLiteDatabase.openDatabase(baseOnly.path, null, SQLiteDatabase.OPEN_READWRITE).use { db ->
            db.rawQuery("SELECT json FROM LocalLibrary", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(libraryJson("checkpointed"), it.getString(0))
            }
        }
        reserveDatabaseAside(snapshot, "20261201-121000")
        createAndroidDatabaseDriver(context, snapshot.name).use {
            assertEquals(libraryJson("only in WAL"), AppDatabase(it).localLibraryQueries.select().executeAsOne())
        }
    }

    @Test
    fun unreadableSourceKeepsRestoreMarkerAndRetryRecoversIt() {
        createAndroidDatabaseDriver(context, name).use { AppDatabase(it).localLibraryQueries.upsert(libraryJson("saved")) }
        val source = path.resolveSibling("saved-file")
        assertTrue(path.renameTo(source))
        isolated.writeText("not a sqlite database")
        writeDatabaseMarker(restore, isolated.name)
        createAndroidDatabaseDriver(context, name).use {
            assertEquals(null, AppDatabase(it).localLibraryQueries.select().executeAsOneOrNull())
        }
        assertEquals(isolated.name, restore.readText())
        assertEquals("not a sqlite database", isolated.readText())
        assertFalse(StartupNotice.LocalLibraryRestored in StartupNotices.notices.value)
        assertTrue(isolated.renameTo(path.resolveSibling("unreadable-backup")))
        assertTrue(source.renameTo(isolated))
        createAndroidDatabaseDriver(context, name).use {
            assertEquals(libraryJson("saved"), AppDatabase(it).localLibraryQueries.select().executeAsOne())
        }
        assertFalse(restore.exists())
    }

    @Test
    fun retryAfterSqliteRejectsTheRestoreDoesNotLoseTheMarker() {
        createAndroidDatabaseDriver(context, name).use { AppDatabase(it).localLibraryQueries.upsert(libraryJson("old")) }
        assertTrue(path.renameTo(isolated))
        createAndroidDatabaseDriver(context, name).use {
            it.execute(null, """CREATE TRIGGER deny_restore BEFORE INSERT ON LocalLibrary
                BEGIN SELECT RAISE(ABORT, 'synthetic write failure'); END""", 0)
        }
        writeDatabaseMarker(restore, isolated.name)
        createAndroidDatabaseDriver(context, name).use {
            assertFailsWith<Exception> { AppDatabase(it).localLibraryQueries.select().executeAsOneOrNull() }
        }
        assertTrue(restore.exists())
        assertTrue(isolated.isFile)
        SQLiteDatabase.openDatabase(path.path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("DROP TRIGGER deny_restore")
        }
        createAndroidDatabaseDriver(context, name).use {
            assertEquals(libraryJson("old"), AppDatabase(it).localLibraryQueries.select().executeAsOne())
        }
        assertFalse(restore.exists())
    }

    @Test
    fun pendingRestoreDoesNotOverwriteAnExistingLibrary() {
        createAndroidDatabaseDriver(context, name).use { AppDatabase(it).localLibraryQueries.upsert(libraryJson("old")) }
        assertTrue(path.renameTo(isolated))
        createAndroidDatabaseDriver(context, name).use { AppDatabase(it).localLibraryQueries.upsert(libraryJson("new")) }
        writeDatabaseMarker(restore, isolated.name)
        createAndroidDatabaseDriver(context, name).use {
            assertEquals(libraryJson("new"), AppDatabase(it).localLibraryQueries.select().executeAsOne())
        }
        assertFalse(restore.exists())
        assertTrue(isolated.isFile)
    }

    private fun libraryJson(title: String): String = LocalLibraryStore.LibraryJson.encodeToString(
        LocalLibraryDocument.serializer(), LocalLibraryDocument(listOf(LocalPlaylist("playlist-1", title))),
    )

    private fun File.resolveSibling(name: String) = File(parentFile, name)
}
