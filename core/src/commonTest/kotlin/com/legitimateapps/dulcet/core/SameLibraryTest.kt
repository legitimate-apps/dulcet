package com.legitimateapps.dulcet.core

import app.cash.sqldelight.db.QueryResult
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.*

/** A server that answers as another instance, with the same songs behind its ids or with other ones. */
class SameLibraryTest {
    private val old = ServerIdentityPolicy.identity("dulcet", "before")
    private val restored = ServerIdentityPolicy.identity("dulcet", "restored")

    private class Server(var identity: String) {
        val songs = mutableMapOf<String, CacheTrackRecord>()
        var asked = 0
        var failure: DomainError? = null
    }

    private fun song(id: String, title: String = "Song $id", artist: String = "Artist", album: String = "Album",
        millis: Long = 200_000) = CacheTrackRecord(id, "album", title, albumTitle = album,
        credits = listOf(CacheCredit(CreditRole.Artist, artist, "artist")), durationMilliseconds = millis)

    private fun gate(store: DulcetDatabaseStore, server: Server, id: String = ID) = ServerIdentityGate(store.database, id,
        AccountConnectionRequest("https://music.example", "listener", "fixture"),
        askSongs = { ids ->
            server.asked += 1
            server.failure?.let { HeldSongResult.Failed(it) }
                ?: HeldSongResult.Answered(HeldSongAnswers(server.identity, ids.associateWith { server.songs[it] }))
        },
        connect = {
            AccountConnectionResult.Connected(ConnectedAccount("https://music.example", false, "1.16.1", true, "dulcet", "1",
                CapabilitySet(emptyMap(), UserPermissions(false, false, false, false, false), false), emptyList(),
                serverIdentity = server.identity))
        })

    private fun held(store: DulcetDatabaseStore, count: Int, downloads: Int = 0, id: String = ID) {
        val database = store.database
        SeenCacheStore(store, SeenCacheWallClock { 1 }).bind(CacheBinding(id, "https://music.example", "listener"))
        ServerIdentityStore(database).accept(id, old)
        repeat(count) { index ->
            val raw = index.toString().padStart(3, '0')
            store.driver.execute(null, """INSERT INTO cache_track(server_id, raw_id, album_raw_id, title, normalized_title,
                album_title, normalized_album_title, artist_name, duration_milliseconds, fetched_epoch, issue_seq, last_access_wall)
                VALUES ('$id', '$raw', 'album', 'Song $raw', 'song $raw', 'Album', 'album', 'Artist', 200000, 'scan', 1, 1)""", 0)
            if (index < downloads) database.downloadsQueries.insertDownload(id, raw, "original", "download-$raw", "$raw.flac", 10)
        }
    }

    /** What the person would lose: files, queue, position, and every change still to be sent. */
    private suspend fun owned(store: DulcetDatabaseStore) {
        val database = store.database
        database.queueQueries.insertQueueStateIfMissing(ID)
        database.queueQueries.insertQueueEntry(ID, "entry", "001", "album", "album", "Album", "play_now", 0, 0, 200_000, "album")
        database.resumePositionQueries.save(ID, "001", 42_000)
        store.driver.execute(null, "INSERT INTO mutation_outbox VALUES ('$ID', '002', 'starred', 'true', 1, 1)", 0)
        PersistentScrobbleOutbox(database, OutboxWallClock { 100 }).persistForAtLeastOnceDelivery(
            RecordedPlaybackEvent.SubmittedPlay(ProviderItemId(ID, "003"), PlaybackWallClockTime(50)))
    }

    private fun dump(store: DulcetDatabaseStore, vararg tables: String): String = tables.joinToString("\n") { table ->
        fun <T> rows(sql: String, columns: Int, read: (List<String?>) -> T): List<T> = store.driver.executeQuery(null, sql, { cursor ->
            val out = mutableListOf<T>()
            while (cursor.next().value) out += read(List(columns) { cursor.getString(it) })
            QueryResult.Value(out)
        }, 0).value
        val columns = rows("SELECT name FROM pragma_table_info('$table')", 1) { it[0]!! }
        table + rows("SELECT ${columns.joinToString { "quote($it)" }} FROM $table ORDER BY 1, 2", columns.size) { it.joinToString() }
    }

    private val ownedTables = arrayOf("download", "queue_state", "queue_entry", "resume_position", "mutation_outbox", "scrobble_outbox")
    private val everyTable = ownedTables + arrayOf("cache_track", "cache_album", "cache_list", "cache_epoch", "my_library_state",
        "library_depth_entry", "sync_checkpoint", "connection_enrollment", "server_route")

    private fun deviceTest(block: suspend (DulcetDatabaseStore) -> Unit) = runTest {
        val store = DulcetDatabaseStore.open(createTestDriver())
        try { block(store) } finally { OtherLibraries.forget(ID); store.close() }
    }

    @Test fun aRestoredServerAndTheReturnToTheEarlierOneKeepEverythingAndReadAgain() = deviceTest { store ->
        held(store, 40, downloads = 20)
        owned(store)
        val library = store.database.myLibraryQueries
        library.ensureState(ID)
        library.updateRead("2026-12-24T10:00:00Z songs=12:set", 1, 5, 6, ID)
        val before = dump(store, *ownedTables)
        assertTrue("download-019" in before && "42000" in before && "'starred'" in before && "'003'" in before, before)
        val server = Server(restored)
        // Songs added after the backup are gone, one was retagged, one id now names another song.
        repeat(40) { index -> index.toString().padStart(3, '0').let { if (index % 3 != 0) server.songs[it] = song(it) } }
        server.songs["001"] = song("001", title = "Song 001 (Remastered)")
        server.songs["002"] = song("002", "Something else", "Someone", "Elsewhere", 90_000)

        assertNull(gate(store, server).validate())
        assertEquals(restored, ServerIdentityStore(store.database).read(ID))
        assertEquals(before, dump(store, *ownedTables))
        assertEquals(40, store.database.serverDataQueries.selectComparableOtherSongIds(ID).executeAsList().size + 20, "no song row went")
        assertFalse("'scan'" in dump(store, "cache_track"), "no row still counts as current")
        val state = library.selectState(ID).executeAsOne()
        assertEquals(1L, state.complete, "automatic downloads are judged by the last complete read, not by an unread one")
        assertEquals(" songs=12:set", state.library_clock, "the songs that read named stay, its moment does not")

        server.identity = old
        assertNull(gate(store, server).validate())
        assertEquals(old, ServerIdentityStore(store.database).read(ID))
        assertEquals(before, dump(store, *ownedTables))
        assertNull(gate(store, server).validate())
        assertEquals(2, server.asked, "an unchanged identity asks about no songs")
    }

    @Test fun anotherLibraryChangesNothingAndIsAskedAboutOnce() = deviceTest { store ->
        held(store, 40, downloads = 20)
        owned(store)
        val before = dump(store, *everyTable)
        val server = Server(restored)
        assertEquals(DomainError.Protocol.ServerIdentityChanged, gate(store, server).validate(), "it knows none of the ids")
        // The same ids, naming other songs; most of them the same would not outweigh two.
        repeat(40) { index -> index.toString().padStart(3, '0').let { server.songs[it] = song(it) } }
        assertEquals(DomainError.Protocol.ServerIdentityChanged, gate(store, server).validate())
        assertEquals(1, server.asked, "one answer lasts until the person decides or the identity changes")
        server.identity = ServerIdentityPolicy.identity("dulcet", "another")
        SameLibraryCheck.sample(store.database, ID).take(2).forEach {
            server.songs[it.rawId] = song(it.rawId, "Other ${it.rawId}", "Someone", "Elsewhere", 90_000)
        }
        assertEquals(DomainError.Protocol.ServerIdentityChanged, gate(store, server).validate())
        assertEquals(2, server.asked)
        assertEquals(before, dump(store, *everyTable))
    }

    @Test fun aServerThatDoesNotAnswerDecidesNothingAndIsAskedAgain() = deviceTest { store ->
        held(store, 40, downloads = 20)
        owned(store)
        val before = dump(store, *everyTable)
        val server = Server(restored).apply { failure = DomainError.Transport.Timeout }
        assertEquals(DomainError.Transport.Timeout, gate(store, server).validate())
        assertEquals(before, dump(store, *everyTable))
        server.failure = null
        repeat(40) { index -> index.toString().padStart(3, '0').let { server.songs[it] = song(it) } }
        assertNull(gate(store, server).validate())
        assertEquals(restored, ServerIdentityStore(store.database).read(ID))
    }

    @Test fun fewSongsNeedNearlyAllAndNoSongsNeedNothingToLose() = deviceTest { store ->
        val held = List(4) { HeldSong("$it", "Song $it", "Artist", "Album", 200_000) }
        fun same(songs: Int, matching: Int) = SameLibraryCheck.isSame(held.take(songs),
            held.take(songs).mapIndexed { index, it -> it.rawId to if (index < matching) song(it.rawId) else null }.toMap())
        assertEquals(listOf(true, false, true, false, true, false, true, false),
            listOf(same(1, 1), same(1, 0), same(2, 1), same(2, 0), same(3, 2), same(3, 1), same(4, 2), same(4, 1)))

        held(store, 0, id = "empty")
        assertNull(gate(store, Server(restored), "empty").validate(), "nothing is held")
        assertEquals("https://music.example", store.database.seenCacheQueries.selectBinding("empty").executeAsOne().normalized_base_url)
        held(store, 0)
        owned(store)
        val before = dump(store, *everyTable)
        assertEquals(DomainError.Protocol.ServerIdentityChanged, gate(store, Server(restored)).validate(),
            "a queue and waiting changes with no song to compare are the person's to decide")
        assertEquals(before, dump(store, *everyTable))
    }

    @Test fun waitingChangesAreSentOnlyAfterTheSongsMatchAndListsAreReadAgain() = sessionTest { env ->
        val id = SessionEnv.BINDING.serverId
        held(env.database, 8, id = id)
        val server = Server(old)
        repeat(8) { index -> index.toString().padStart(3, '0').let { server.songs[it] = song(it) } }
        val starsWhenSettled = mutableListOf<Int>()
        val session = LibraryReaderSession(env.database.database, env.cache(), env.server, env.scope, formPost = false,
            foreground = false, validateServerIdentity = {
                gate(env.database, server, id).validate().also { starsWhenSettled += env.server.count("star") }
            })
        session.reader.connect()
        val list = session.reader.open(LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName), Publications(env.server.base))
        advanceUntilIdle()
        suspend fun returnWithAFavourite(album: Int) {
            session.reader.setOnline(false)
            session.favourites.setFavourite(LibraryEntityRef(LibraryEntityKind.Album, albumId(album)), true)
            session.reader.reconnect()
            advanceUntilIdle()
        }
        returnWithAFavourite(4)
        val read = env.server.count("getAlbumList2")
        returnWithAFavourite(5)
        assertEquals(read, env.server.count("getAlbumList2"), "the same server with the same last scan is not read again")
        server.identity = restored
        server.failure = DomainError.Transport.Timeout
        returnWithAFavourite(6)
        assertEquals(2, env.server.count("star"), "nothing goes out while the server has not answered about the songs")
        assertEquals(1L, session.favourites.pendingCount())
        server.failure = null
        returnWithAFavourite(7)
        assertEquals(2, starsWhenSettled.last(), "the songs were compared before either change went out")
        assertEquals(4, env.server.count("star"))
        assertEquals(0L, session.favourites.pendingCount())
        assertTrue(env.server.count("getAlbumList2") > read, "a restored server is read again, though it names the same last scan")
        list.close()
    }

    private companion object { const val ID = "same-library" }
}
