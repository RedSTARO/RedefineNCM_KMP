package com.leejlredstar.redefinencm.kmp.data.local

import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.db.SqlPreparedStatement
import com.leejlredstar.redefinencm.kmp.data.db.AppDatabase
import com.leejlredstar.redefinencm.kmp.player.MediaInfo
import com.leejlredstar.redefinencm.kmp.util.decodeBackupLocalLibrary
import com.leejlredstar.redefinencm.kmp.util.encodeSettingsBackup
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The local library keeps tracks of any provider by provider and id, and survives a restart. */
class LocalLibraryStoreTest {
    private val driver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { AppDatabase.Schema.create(it) }
    private val database = AppDatabase(driver)
    private var clock = 1_000L
    private fun store() = LocalLibraryStore(database) { clock++ }

    private val neteaseSong = MediaInfo(
        id = "347230",
        title = "海阔天空",
        artist = "Beyond",
        artworkUri = "https://p1.music.126.net/cover.jpg",
        duration = 326_000,
    )
    private val qqSong = MediaInfo(
        id = "qq:0039MnYb0qxYhV",
        title = "晴天",
        artist = "周杰伦",
        // A device's own artwork file is never stored.
        artworkUri = "content://media/cover/1",
        duration = 269_000,
    )

    @AfterTest
    fun close() = driver.close()

    @Test
    fun unreadableDocumentsCannotBeOverwrittenByANewPlaylist() = runBlocking {
        for (stored in listOf(
            "{broken",
            """{"playlists":[{"id":"owned","name":"Keep","kind":"FUTURE_KIND"}]}""",
            """{"playlists":[{"id":"owned","name":"Keep","kind":null}]}""",
            """{"playlists":[],"futureMetadata":{"owner":"Keep"}}""",
            """{"playlists":[{"id":"owned","name":"Keep","futureMetadata":42}]}""",
        )) {
            database.localLibraryQueries.upsert(stored)
            val library = store()
            assertTrue(library.createPlaylist("New").isFailure, stored)
            assertTrue(library.readFailed.value)
            assertEquals(stored, database.localLibraryQueries.select().executeAsOne())
        }
    }

    @Test
    fun aReadFailureDoesNotEmitAnEmptyLibraryAndExistingSubscribersRecoverOnRetry() = runBlocking {
        withTimeout(5_000) {
            val stored = "{broken"
            database.localLibraryQueries.upsert(stored)
            val library = store()
            val firstDocument = async(start = CoroutineStart.UNDISPATCHED) { library.updates().first() }
            library.readFailed.first { it }
            assertFalse(firstDocument.isCompleted)
            assertTrue(library.reload().isFailure)
            assertEquals(stored, database.localLibraryQueries.select().executeAsOne())

            database.localLibraryQueries.upsert("""{"playlists":[{"id":"owned","name":"Recovered"}]}""")
            library.reload().getOrThrow()

            assertEquals(listOf("Recovered"), firstDocument.await().playlists.map { it.name })
            assertFalse(library.readFailed.value)
            library.createPlaylist("After recovery").getOrThrow()
            assertEquals(listOf("Recovered", "After recovery"), store().snapshot().playlists.map { it.name })
        }
    }

    @Test
    fun aFailedReloadPreservesTheLastSnapshotAndBlocksWritesToTheDamagedRow() = runBlocking {
        val library = store()
        library.createPlaylist("Saved").getOrThrow()
        val original = database.localLibraryQueries.select().executeAsOne()
        database.localLibraryQueries.upsert("{broken")

        assertTrue(library.reload().isFailure)
        assertTrue(library.readFailed.value)
        assertEquals(listOf("Saved"), library.updates().first().playlists.map { it.name })
        assertTrue(library.createPlaylist("Must not write").isFailure)
        assertEquals("{broken", database.localLibraryQueries.select().executeAsOne())

        database.localLibraryQueries.upsert(original)
        library.reload().getOrThrow()
        assertFalse(library.readFailed.value)
        assertEquals(listOf("Saved"), library.snapshot().playlists.map { it.name })
    }

    @Test
    fun historicalDefaultsAndTracksFromUnknownProvidersSurviveAnEdit() = runBlocking {
        database.localLibraryQueries.upsert("""{"playlists":[{"id":"owned","name":"Old","tracks":[{"provider":"future-service","rawId":"track","title":"Keep"}]}]}""")
        val library = store()
        assertEquals(LocalPlaylist.Kind.PLAYLIST, library.snapshot().playlist("owned")!!.kind)
        library.renamePlaylist("owned", "Renamed").getOrThrow()
        val restarted = store().snapshot().playlist("owned")!!
        assertEquals("Renamed", restarted.name)
        assertEquals("future-service:track", restarted.tracks.single().key)
        assertEquals("Keep", restarted.tracks.single().title)
    }

    @Test
    fun cancellationAfterTheDatabaseWriteStillPublishesTheCommittedDocument() = runBlocking {
        var afterWrite: () -> Unit = {}
        val hooked = object : SqlDriver by driver {
            override fun execute(identifier: Int?, sql: String, parameters: Int, binders: (SqlPreparedStatement.() -> Unit)?): QueryResult<Long> {
                val result = driver.execute(identifier, sql, parameters, binders)
                if (sql.contains("INTO LocalLibrary")) afterWrite()
                return result
            }
        }
        val library = LocalLibraryStore(AppDatabase(hooked)) { clock++ }
        assertTrue(library.snapshot().playlists.isEmpty())
        val worker = launch(start = CoroutineStart.LAZY) { library.createPlaylist("Committed") }
        afterWrite = { worker.cancel() }
        worker.start()
        worker.join()
        assertTrue(worker.isCancelled)
        assertTrue("Committed" in database.localLibraryQueries.select().executeAsOne())
        assertEquals(listOf("Committed"), library.snapshot().playlists.map { it.name })
    }

    @Test
    fun aPlaylistHoldsTracksOfEveryProviderOnceAndSurvivesARestart() = runBlocking {
        val store = store()
        val playlist = store.createPlaylist("  混合  ", listOf(neteaseSong)).getOrThrow()
        assertEquals("混合", playlist.name)

        assertEquals(1, store.addTracks(playlist.id, listOf(qqSong, neteaseSong)).getOrThrow())

        val restarted = store().snapshot()
        val tracks = restarted.playlist(playlist.id)!!.tracks
        assertEquals(listOf("ncm:347230", "qq:0039MnYb0qxYhV"), tracks.map { it.key })
        assertEquals("", tracks[1].artworkUri)
        // Played back, each track carries the id the player and the providers read.
        assertEquals(listOf("347230", "qq:0039MnYb0qxYhV"), tracks.map { it.toMediaInfo()!!.id })
    }

    @Test
    fun renamingRemovingAndDeletingChangeOnlyTheirPlaylist() = runBlocking {
        val store = store()
        val kept = store.createPlaylist("留下", listOf(neteaseSong)).getOrThrow()
        val changed = store.createPlaylist("改名", listOf(neteaseSong, qqSong)).getOrThrow()

        store.renamePlaylist(changed.id, "新名字").getOrThrow()
        store.removeTrack(changed.id, "ncm:347230").getOrThrow()
        assertEquals("新名字", store.snapshot().playlist(changed.id)!!.name)
        assertEquals(listOf("qq:0039MnYb0qxYhV"), store.snapshot().playlist(changed.id)!!.tracks.map { it.key })

        store.deletePlaylist(changed.id).getOrThrow()
        assertEquals(listOf(kept.id), store.snapshot().userPlaylists.map { it.id })
        assertTrue(store.addTracks(changed.id, listOf(qqSong)).isFailure)
    }

    @Test
    fun theHeartOfAnyProviderLandsInTheLocalFavourites() = runBlocking {
        val store = store()
        assertFalse(store.snapshot().isFavorite(qqSong.id))

        store.setFavorite(qqSong, favorite = true).getOrThrow()
        store.setFavorite(neteaseSong, favorite = true).getOrThrow()
        val library = store.snapshot()
        assertTrue(library.isFavorite("qq:0039MnYb0qxYhV"))
        assertTrue(library.isFavorite("347230"))
        assertEquals(LocalLibraryStore.FavoritesName, library.favorites!!.name)
        // The newest favourite comes first, as in the services' own liked lists.
        assertEquals(listOf("ncm:347230", "qq:0039MnYb0qxYhV"), library.favorites!!.tracks.map { it.key })

        store.setFavorite(qqSong, favorite = false).getOrThrow()
        assertFalse(store.snapshot().isFavorite(qqSong.id))
        assertEquals(1, store.snapshot().playlists.count { it.kind == LocalPlaylist.Kind.FAVORITES })
    }

    @Test
    fun aBackupReplacesPlaylistsByIdKeepsTheRestAndJoinsFavourites() = runBlocking {
        val source = store()
        val shared = source.createPlaylist("共享", listOf(neteaseSong)).getOrThrow()
        source.setFavorite(qqSong, favorite = true).getOrThrow()
        val json = encodeSettingsBackup(
            getString = { _, default -> default },
            getBoolean = { _, default -> default },
            localLibrary = source.snapshot(),
        )

        // Another device: the same playlist with other contents, its own playlist, its own favourites.
        val otherDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY).also { AppDatabase.Schema.create(it) }
        try {
            val target = LocalLibraryStore(AppDatabase(otherDriver)) { clock++ }
            val own = target.createPlaylist("本机", listOf(qqSong)).getOrThrow()
            target.setFavorite(neteaseSong, favorite = true).getOrThrow()
            target.importPlaylists(listOf(shared.copy(name = "旧名字", tracks = emptyList()))).getOrThrow()

            target.importPlaylists(decodeBackupLocalLibrary(json).getOrThrow()!!).getOrThrow()

            val library = target.snapshot()
            assertEquals(listOf("ncm:347230"), library.playlist(shared.id)!!.tracks.map { it.key })
            assertEquals("共享", library.playlist(shared.id)!!.name)
            assertTrue(library.playlist(own.id) != null)
            assertEquals(1, library.playlists.count { it.kind == LocalPlaylist.Kind.FAVORITES })
            assertTrue(library.isFavorite(neteaseSong.id) && library.isFavorite(qqSong.id))
        } finally {
            otherDriver.close()
        }
    }

    @Test
    fun aBackupWithoutALibraryCarriesNone() {
        assertEquals(null, decodeBackupLocalLibrary("""{"server":"http://server/"}""").getOrThrow())
        assertEquals(null, decodeBackupLocalLibrary("""{"localLibrary":null}""").getOrThrow())
    }

    /**
     * A hand-edited file or one from a newer build must not empty a playlist or turn an unknown
     * kind into a plain one: its library section is refused as a whole.
     */
    @Test
    fun aLibrarySectionThisBuildCannotReadExactlyIsRefused() {
        val playlist = """{"id":"p1","name":"Mine","kind":"PLAYLIST","tracks":[]}"""
        assertEquals(1, decodeBackupLocalLibrary("""{"localLibrary":[$playlist]}""").getOrThrow()!!.size)
        for (section in listOf(
            """[{"id":"p1","name":"Mine","kind":"PLAYLIST","tracks":null}]""",
            """[{"id":"p1","name":"Mine","kind":"SMART","tracks":[]}]""",
            """[{"id":"p1","name":"Mine","kind":"PLAYLIST","tracks":[],"futureField":1}]""",
        )) {
            assertTrue(decodeBackupLocalLibrary("""{"localLibrary":$section}""").isFailure, section)
        }
    }
    @Test
    fun ordinaryIdsSurviveFavoritesCollisionsAndRepeatedBackupImport() = runBlocking {
        val store = store()
        val localFavorites = LocalPlaylist("shared:id", "Local likes", LocalPlaylist.Kind.FAVORITES,
            tracks = listOf(LocalTrack.from(neteaseSong, 1L)!!))
        store.importPlaylists(listOf(localFavorites)).getOrThrow()
        val ordinary = LocalPlaylist("shared:id", "Ordinary", tracks = listOf(LocalTrack.from(qqSong, 2L)!!))
        val foreignFavorites = localFavorites.copy(id = "foreign:likes", tracks = ordinary.tracks + localFavorites.tracks)
        val incoming = listOf(ordinary, foreignFavorites)
        store.importPlaylists(incoming).getOrThrow()
        val snapshot = store.snapshot()
        assertEquals(ordinary, snapshot.playlist(ordinary.id))
        assertEquals(listOf("ncm:347230", "qq:0039MnYb0qxYhV"), snapshot.favorites!!.tracks.map { it.key })
        val encoded = encodeSettingsBackup({ _, d -> d }, { _, d -> d }, localLibrary = snapshot)
        store.importPlaylists(decodeBackupLocalLibrary(encoded).getOrThrow()!!).getOrThrow()
        store.importPlaylists(incoming).getOrThrow()
        assertEquals(snapshot, store.snapshot())
    }

    @Test
    fun aMislabeledTrackThatCannotRoundTripCannotReplaceAPlaylist() = runBlocking {
        val store = store()
        val playlist = store.createPlaylist("Keep", listOf(neteaseSong)).getOrThrow()
        val unplayable = playlist.tracks.single().copy(rawId = "qq:123")
        assertTrue(store.importPlaylists(listOf(playlist.copy(tracks = listOf(unplayable)))).isFailure)
        assertEquals(playlist, store.snapshot().playlist(playlist.id))
    }
}
