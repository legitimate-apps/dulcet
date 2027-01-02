package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Playlist editing through the production reader session (spec §18.6, CONF-89..91 in core): every
 * edit is in the publication of the tap before any request, is sent as a verified whole list or an
 * append — never as a server-side position — and is read back. [FakePlaylistServer] carries the
 * reference server's measured semantics, including the positional removal that makes a stale
 * index remove the wrong song.
 */
class PlaylistEditingTest {
    // ---- The hazard, and the fake's fidelity to it -------------------------------------------------

    @Test
    fun theFakeServerRemovesByPositionAgainstTheListAsItIsNow() = playlistTest { env ->
        // The control every prevention test below stands on: without the editor, a stale index
        // removes the wrong song, exactly as CONF-88 measured on the reference server.
        val p = env.server.add("Mix", listOf("song-1", "song-2", "song-3", "song-4"))
        val view = p.entries.toList()
        env.server.requestRepeated("updatePlaylist", listOf("playlistId" to p.id, "songIndexToRemove" to "0"), false)
        env.server.requestRepeated("updatePlaylist", listOf("playlistId" to p.id, "songIndexToRemove" to view.indexOf("song-3").toString()), false)
        assertEquals(listOf("song-2", "song-3"), p.entries, "the stale index 2 removed song-4, not the song-3 it was aimed at")
    }

    @Test
    fun undoRestoresRunsAfterTheirSurvivingCopiesInOneEdit() = playlistTest { env ->
        val original = listOf("song-1", "song-2", "song-2", "song-3", "song-2", "song-4")
        val p = env.server.add("Mix", original)
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.setOnline(false)
        val edits = session.playlists
        val removed = setOf(0, 3, 4)
        assertEquals(PlaylistEditRecord.Pending, edits.remove(p.id, removed, original))
        assertEquals(PlaylistEditRecord.CompactedAway, edits.restore(p.id, removed, original))
        assertEquals(original, detail.last.items.map { it.rawId })
        edits.remove(p.id, removed, original)
        edits.move(p.id, 2, 1, listOf("song-2", "song-2", "song-4"))
        edits.append(p.id, listOf("song-5"))
        assertEquals(PlaylistEditRecord.Pending, edits.restore(p.id, removed, original))
        assertEquals(listOf("song-1", "song-2", "song-4", "song-2", "song-3", "song-2", "song-5"), detail.last.items.map { it.rawId })
    }

    @Test
    fun aRemovalAimedAtAMovedListIsRefusedAndRemovesNothing() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2", "song-3", "song-4"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        val view = detail.last.items.map { it.rawId }
        session.setOnline(false)
        assertEquals(PlaylistEditRecord.Pending, session.playlists.remove(p.id, setOf(2), view))
        assertEquals(listOf("song-1", "song-2", "song-4"), detail.last.items.map { it.rawId }, "the removal is in the publication of the tap")
        // Another client removes the first entry while this device is offline.
        p.entries.removeAt(0)
        env.server.log.clear()
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(listOf("song-2", "song-3", "song-4"), p.entries, "nothing was removed: the edit's base no longer matched")
        assertTrue(env.server.writes().isEmpty(), "no write was sent: ${env.server.writes()}")
        val refused = assertIs<PlaylistEditOutcome.ChangedElsewhere>(env.outcomes.last())
        assertEquals(listOf("song-2", "song-3", "song-4"), refused.serverEntries)
        assertEquals(listOf("song-2", "song-3", "song-4"), detail.last.items.map { it.rawId }, "the person now sees the server's list")
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun removingTheFirstOfTwoIdenticalSongsKeepsTheSecond() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.setOnline(false)
        session.playlists.remove(p.id, setOf(0), detail.last.items.map { it.rawId })
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(listOf("0"), env.server.writes().single().all("songIndexToRemove"))
    }

    @Test
    fun equalSongsKeepTheirContributorsAndTheRemovalNamesTheEntry() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-1"))
        env.server.identifiesEntries = true
        env.server.detail = { body ->
            var at = 2 - p.entries.size
            body.replace("\"entry\"", "\"dulcetPeople\":2,\"entry\"")
                .replace(Regex("\"title\"")) { "\"dulcetAddedBy\":\"${at++}\",\"title\"" }
        }
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        fun people() = detail.last.items.map { (it as LibraryItem.Track).addedBy?.name }
        assertEquals(listOf("0", "1"), people())
        val before = detail.last.playlistEditKeys()
        session.playlists.move(p.id, 0, 1, before)
        assertEquals(PlaylistEditRecord.StaleView, session.playlists.remove(p.id, setOf(0), before))
        assertEquals(listOf("1", "0"), people())
        session.playlists.remove(p.id, setOf(1), detail.last.playlistEditKeys())
        assertEquals(listOf("1"), people())
        advanceUntilIdle()
        assertEquals("place-0", env.server.writes().single().one("dulcetEntryIdToRemove"))
        assertEquals(listOf("1"), people())
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
    }

    @Test
    fun removingTheLastEntryLeavesAnEmptyPlaylist() = playlistTest { env ->
        env.server.identifiesEntries = true
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.playlists.remove(p.id, setOf(0), detail.last.playlistEditKeys())
        advanceUntilIdle()
        assertTrue(p.entries.isEmpty())
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
    }

    @Test
    fun aPlaylistWithAMissingFileOpensAndKeepsItsHiddenPlaces() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2", "song-3"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.detail = { it.substringBeforeLast(",{") + "]}" }
        detail.handle.refresh()
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-2"), detail.last.items.map { it.rawId })
        assertEquals(PlaylistEditRecord.NotCached, session.playlists.move(p.id, 0, 1, listOf("song-1", "song-2")))
        assertEquals(PlaylistEditRecord.NotCached, session.playlists.remove(p.id, setOf(1), listOf("song-1", "song-2")))
        advanceUntilIdle()
        assertTrue(env.server.writes().isEmpty())
    }

    @Test
    fun aRemovalOnAnUnchangedListSendsTheVerifiedPositionAndIsReadBack() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2", "song-3", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.log.clear()
        // Remove the SECOND song-2: duplicates are positions, never ids (§18.6).
        assertEquals(PlaylistEditRecord.Pending, session.playlists.remove(p.id, setOf(3), detail.last.items.map { it.rawId }))
        val tap = detail.all.last()
        assertEquals(0, tap.requestsIssued, "shown before any request")
        assertEquals(listOf("song-1", "song-2", "song-3"), tap.value.items.map { it.rawId })
        assertTrue(assertIs<LibraryItem.Playlist>(tap.value.header).pendingChanges)
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-2", "song-3"), p.entries)
        // A removal only: the verified position of the entry chosen, never a whole list (§18.6).
        val write = env.server.writes().single()
        assertEquals("updatePlaylist", write.endpoint)
        assertEquals(listOf("playlistId" to p.id, "songIndexToRemove" to "3"), write.parameters)
        assertTrue(write.formPost, "repeated parameters travel as a form body when the server advertises formPost")
        assertEquals(listOf("getPlaylist", "updatePlaylist", "getPlaylist"), env.server.log.map { it.endpoint }, "verified, written, read back")
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
        assertFalse(assertIs<LibraryItem.Playlist>(detail.last.header).pendingChanges)
    }

    @Test
    fun aPendingEditLooksAtTheDownloadedFilesOnceHoweverLongTheListIs() = playlistTest { env ->
        // Each look checks every downloaded file. Once per song, a long downloaded playlist held the
        // reader's thread for minutes, and its edit with it.
        suspend fun TestScope.looks(length: Int): Int {
            val p = env.server.add("List of $length", (1..length).map { "song-$it" })
            var looks = 0
            val session = env.session(downloads = DownloadedTrackSource { looks += 1; setOf("song-1") })
            val detail = env.open(session, LibraryQuery.Playlist(p.id))
            advanceUntilIdle()
            session.setOnline(false)
            looks = 0
            assertEquals(PlaylistEditRecord.Pending, session.playlists.remove(p.id, setOf(1), detail.last.items.map { it.rawId }))
            assertEquals(length - 1, detail.last.items.size)
            return looks
        }
        val short = looks(4)
        assertTrue(short > 0, "control: the files were looked at")
        assertEquals(short, looks(40))
    }

    @Test
    fun aMoveIsTheWholeListInItsNewOrder() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2", "song-3"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        assertEquals(PlaylistEditRecord.Pending, session.playlists.move(p.id, 2, 0, detail.last.items.map { it.rawId }))
        assertEquals(listOf("song-3", "song-1", "song-2"), detail.last.items.map { it.rawId })
        advanceUntilIdle()
        assertEquals(listOf("song-3", "song-1", "song-2"), p.entries)
        assertEquals("Mix", p.name, "a replace keeps the playlist's header")
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
    }

    @Test
    fun emptyingAPlaylistRemovesEveryVerifiedIndex() = playlistTest { env ->
        // The one positional write: a replace with no songs is ignored by the reference server.
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.playlists.remove(p.id, setOf(0, 1), detail.last.items.map { it.rawId })
        advanceUntilIdle()
        assertEquals(emptyList(), p.entries)
        val write = env.server.writes().single()
        assertEquals("updatePlaylist", write.endpoint)
        assertEquals(listOf("1", "0"), write.all("songIndexToRemove"), "descending")
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
    }

    @Test
    fun aReadBackThatDiffersFromWhatWasMeantIsTold() = playlistTest { env ->
        // The server silently drops a song id it does not know (OBSERVED), so the write is `ok`
        // and the list is not what was meant: only the read-back can say so.
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.playlists.insert(p.id, listOf("song-unknown"), 1, detail.last.items.map { it.rawId })
        advanceUntilIdle()
        val diverged = assertIs<PlaylistEditOutcome.Diverged>(env.outcomes.last())
        assertEquals(listOf("song-1", "song-2"), diverged.serverEntries)
        assertEquals(listOf("song-1", "song-2"), detail.last.items.map { it.rawId }, "the screen shows the server's list")
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun aTapOnAViewThatHasSinceMovedIsRefusedAtOnce() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2", "song-3"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        val staleView = listOf("song-9") + detail.last.items.map { it.rawId }
        env.server.log.clear()
        assertEquals(PlaylistEditRecord.StaleView, session.playlists.remove(p.id, setOf(1), staleView))
        assertEquals(PlaylistEditRecord.Invalid, session.playlists.remove(p.id, setOf(3), detail.last.items.map { it.rawId }))
        assertEquals(PlaylistEditRecord.Invalid, session.playlists.move(p.id, 1, 1, detail.last.items.map { it.rawId }))
        advanceUntilIdle()
        assertEquals(0L, session.playlists.pendingCount())
        assertTrue(env.server.log.isEmpty())
    }

    // ---- Appends ------------------------------------------------------------------------------------

    @Test
    fun anAppendIsSentAsAnAppendEvenWhenTheListChangedElsewhere() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.setOnline(false)
        assertEquals(PlaylistEditRecord.Pending, session.playlists.append(p.id, listOf("song-5", "song-5")))
        assertEquals(listOf("song-1", "song-2", "song-5", "song-5"), detail.last.items.map { it.rawId })
        assertEquals(4, assertIs<LibraryItem.Playlist>(detail.last.header).songCount)
        p.entries.removeAt(0)
        session.reader.reconnect()
        advanceUntilIdle()
        assertEquals(listOf("song-2", "song-5", "song-5"), p.entries, "appends are not positional: sent onto whatever is there")
        assertEquals(listOf("songIdToAdd" to "song-5", "songIdToAdd" to "song-5"), env.server.writes().single().parameters.drop(1))
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
    }

    @Test
    fun anAppendToAPlaylistNeverOpenedNeedsNoBase() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val list = env.open(session, LibraryQuery.Playlists)
        advanceUntilIdle()
        assertEquals(PlaylistEditRecord.NotCached, session.playlists.remove(p.id, setOf(0), listOf("song-1")))
        assertEquals(PlaylistEditRecord.Pending, session.playlists.append(p.id, listOf("song-3")))
        assertEquals(2, list.last.playlist(p.id).songCount, "the list's count carries the pending append")
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-3"), p.entries)
    }

    @Test
    fun anAlbumIsAppendedInItsOrder() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        assertEquals(PlaylistEditRecord.Pending, session.playlists.appendAlbum(p.id, "album-1"))
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-10", "song-11", "song-12"), p.entries)
    }

    @Test
    fun aPlaylistFromAnAlbumIsCreatedWithItsSongsOrNotAtAll() = playlistTest { env ->
        val session = env.session()
        val list = env.open(session, LibraryQuery.Playlists)
        advanceUntilIdle()
        session.setOnline(false)
        assertEquals(PlaylistCreateRecord(PlaylistEditRecord.NotCached, null), session.playlists.createFromAlbum("Mix", "album-1"))
        session.setOnline(true)
        advanceUntilIdle()
        assertTrue(env.server.playlists.isEmpty(), "an empty playlist isn't what was asked for")
        assertEquals(PlaylistEditRecord.Pending, session.playlists.createFromAlbum("Mix", "album-1").record)
        advanceUntilIdle()
        assertEquals(listOf("song-10", "song-11", "song-12"), env.server.playlists.single().entries)
        assertEquals(3, list.last.playlist(env.server.playlists.single().id).songCount)
    }

    // ---- Create, details, delete ---------------------------------------------------------------------

    @Test
    fun aCreateIsShownAtTheTapThenSentOnceAndReadBack() = playlistTest { env ->
        val session = env.session()
        val list = env.open(session, LibraryQuery.Playlists)
        advanceUntilIdle()
        env.server.log.clear()
        val created = session.playlists.create("  Road Trip ", listOf("song-2", "song-1", "song-2"), comment = "for the car", isPublic = true)
        assertEquals(PlaylistEditRecord.Pending, created.record)
        val localId = assertNotNull(created.localId)
        val tap = list.all.last()
        assertEquals(0, tap.requestsIssued)
        val pending = tap.value.playlist(localId)
        assertEquals("Road Trip", pending.name)
        assertTrue(pending.local && pending.pendingChanges && pending.editable)
        assertEquals(3, pending.songCount)
        advanceUntilIdle()
        val server = env.server.playlists.single()
        assertEquals(listOf("song-2", "song-1", "song-2"), server.entries)
        assertEquals("for the car", server.comment)
        assertTrue(server.isPublic)
        assertEquals(1, env.server.count("createPlaylist"))
        assertEquals(PlaylistEditOutcome.Created(localId, server.id), env.outcomes.single())
        val shown = list.last.playlist(server.id)
        assertFalse(shown.local || shown.pendingChanges)
        assertTrue(list.last.items.none { it.rawId == localId })
        // The local id keeps working for a screen opened on it.
        val detail = env.open(session, LibraryQuery.Playlist(localId))
        advanceUntilIdle()
        assertEquals(listOf("song-2", "song-1", "song-2"), detail.last.items.map { it.rawId })
    }

    @Test
    fun aLocalIdIsNeverSent() = playlistTest { env ->
        val session = env.session()
        session.setOnline(false)
        val localId = assertNotNull(session.playlists.create("Fresh", listOf("song-1")).localId)
        // Online again, with the create not yet sent: a screen opened on the local id reads nothing.
        session.setOnline(true)
        val detail = env.open(session, LibraryQuery.Playlist(localId))
        assertEquals(listOf("song-1"), detail.last.items.map { it.rawId })
        assertTrue(assertIs<LibraryItem.Playlist>(detail.last.header).local)
        advanceUntilIdle()
        assertTrue(env.server.log.none { request -> request.parameters.any { it.second.startsWith(LOCAL_PLAYLIST_PREFIX) } }, "${env.server.log}")
        session.reader.reconnect()
        advanceUntilIdle()
        val sentIds = env.server.log.flatMap { request -> request.parameters.map { it.second } }
        assertTrue(sentIds.none { it.startsWith(LOCAL_PLAYLIST_PREFIX) }, "a local id reached the server: ${env.server.log}")
        assertEquals(1, env.server.count("createPlaylist"))
        assertTrue(env.server.count("getPlaylist") >= 1, "the created playlist is read back under its server id")
    }

    @Test
    fun editsOfAPlaylistNotYetCreatedFoldIntoItsCreate() = playlistTest { env ->
        val session = env.session()
        session.setOnline(false)
        val localId = assertNotNull(session.playlists.create("Draft", listOf("song-1", "song-2")).localId)
        session.playlists.append(localId, listOf("song-3"))
        session.playlists.rename(localId, "Final")
        session.playlists.move(localId, 2, 0, listOf("song-1", "song-2", "song-3"))
        assertEquals(1L, session.playlists.pendingCount())
        session.reader.reconnect()
        advanceUntilIdle()
        val write = env.server.writes().single()
        assertEquals(listOf("name" to "Final", "songId" to "song-3", "songId" to "song-1", "songId" to "song-2"), write.parameters)
    }

    @Test
    fun deletingAPlaylistNotYetCreatedSendsNothing() = playlistTest { env ->
        val session = env.session()
        val list = env.open(session, LibraryQuery.Playlists)
        session.setOnline(false)
        val localId = assertNotNull(session.playlists.create("Oops").localId)
        assertEquals(PlaylistEditRecord.CompactedAway, session.playlists.delete(localId))
        assertTrue(list.last.items.isEmpty())
        session.reader.reconnect()
        advanceUntilIdle()
        assertTrue(env.server.writes().isEmpty())
    }

    @Test
    fun renameCommentAndVisibilityAreShownAtOnceAndReadBack() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.setOnline(false)
        assertEquals(PlaylistEditRecord.Pending, session.playlists.rename(p.id, "Evening"))
        assertEquals(PlaylistEditRecord.Pending, session.playlists.setComment(p.id, "quiet"))
        assertEquals(PlaylistEditRecord.Pending, session.playlists.setPublic(p.id, true))
        assertEquals(PlaylistEditRecord.Invalid, session.playlists.rename(p.id, "   "))
        val header = assertIs<LibraryItem.Playlist>(detail.last.header)
        assertEquals(Triple("Evening", "quiet", true), Triple(header.name, header.comment, header.isPublic))
        session.reader.reconnect()
        advanceUntilIdle()
        val write = env.server.writes().single()
        assertEquals(setOf("name" to "Evening", "comment" to "quiet", "public" to "true"), write.parameters.drop(1).toSet())
        assertEquals(Triple("Evening", "quiet", true), Triple(p.name, p.comment, p.isPublic))
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Details), env.outcomes.last())
        // Clearing the comment sends an empty one, which the server takes as "none".
        session.setOnline(true)
        session.playlists.setComment(p.id, "")
        advanceUntilIdle()
        assertNull(p.comment)
    }

    @Test
    fun aRenameBackToTheServersNameLeavesNoChange() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.setOnline(false)
        session.playlists.rename(p.id, "Other")
        assertEquals(PlaylistEditRecord.CompactedAway, session.playlists.rename(p.id, "Mix"))
        assertEquals(PlaylistEditRecord.Unchanged, session.playlists.rename(p.id, "Mix"))
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        session.playlists.move(p.id, 0, 0, detail.last.items.map { it.rawId }).let { assertEquals(PlaylistEditRecord.Invalid, it) }
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun aRenameAnotherClientOverrodeLosesToTheServer() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        // Made while connected, its send timing out: a change made OFFLINE is sent by the reconnect
        // before anything is read (§16.14 step 1), so it would be newer than any read here (§18.3).
        env.server.failWithError["updatePlaylist"] = DomainError.Transport.Timeout
        session.playlists.rename(p.id, "Mine")
        advanceUntilIdle()
        env.server.failWithError.clear()
        p.name = "Theirs"
        detail.handle.refresh() // a live read issued after the change shows a third value
        advanceUntilIdle()
        env.server.log.clear()
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals("Theirs", p.name)
        assertTrue(env.server.writes().isEmpty())
        assertEquals(PlaylistEditOutcome.Superseded(p.id, setOf(PlaylistDetailField.Name)), env.outcomes.last())
    }

    @Test
    fun aDeleteHidesThePlaylistAtOnceAndTheListIsReadAgain() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val keep = env.server.add("Keep", listOf("song-2"))
        val session = env.session()
        val list = env.open(session, LibraryQuery.Playlists)
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.log.clear()
        assertEquals(PlaylistEditRecord.Pending, session.playlists.delete(p.id))
        assertEquals(listOf(keep.id), list.last.items.map { it.rawId })
        assertEquals(LibraryFreshness.Unavailable(LibraryUnavailableReason.Gone), detail.last.freshness)
        assertEquals(PlaylistEditRecord.Deleted, session.playlists.append(p.id, listOf("song-3")))
        advanceUntilIdle()
        assertEquals(listOf(keep.id), env.server.playlists.map { it.id })
        assertEquals(listOf("deletePlaylist", "getPlaylists"), env.server.log.map { it.endpoint })
        assertEquals(listOf(keep.id), list.last.items.map { it.rawId })
        assertEquals(LibraryFreshness.Unavailable(LibraryUnavailableReason.Gone), detail.last.freshness)
    }

    // ---- Permissions -----------------------------------------------------------------------------------

    @Test
    fun anotherUsersPlaylistIsNotEditableAndNothingIsQueued() = playlistTest { env ->
        val theirs = env.server.add("Theirs", listOf("song-1"), owner = "someone-else", isPublic = true)
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(theirs.id))
        advanceUntilIdle()
        assertFalse(assertIs<LibraryItem.Playlist>(detail.last.header).editable)
        val view = detail.last.items.map { it.rawId }
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.rename(theirs.id, "Mine"))
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.append(theirs.id, listOf("song-2")))
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.remove(theirs.id, setOf(0), view))
        assertEquals(PlaylistEditRecord.NotEditable, session.playlists.delete(theirs.id))
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun aServerRefusalIsToldAndTheOverlayGoes() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.failWithCode["updatePlaylist"] = 50
        session.playlists.rename(p.id, "Nope")
        advanceUntilIdle()
        val refused = assertIs<PlaylistEditOutcome.NotSaved>(env.outcomes.last())
        assertEquals(DomainError.Auth.Forbidden, refused.error)
        assertEquals("Mix", assertIs<LibraryItem.Playlist>(detail.last.header).name)
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun aWriteStep70AfterAnOkReadDoesNotMarkThePlaylistNotFound() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.failWithCode["updatePlaylist"] = 70
        session.playlists.append(p.id, listOf("song-2"))
        advanceUntilIdle()
        val refused = assertIs<PlaylistEditOutcome.NotSaved>(env.outcomes.last())
        assertTrue(refused.error.isNotFound(), "${refused.error}")
        assertEquals(LibraryItemsState.Present, detail.last.itemsState, "playlist page must not become notFound")
        assertEquals(listOf("song-1"), detail.last.items.map { it.rawId }, "playlist page must not be emptied")
        assertEquals(false, session.reader.cache.playlist(p.id)?.row?.gone, "playlist must not be marked gone in cache")
        env.server.failWithCode.clear()
        assertEquals(PlaylistEditRecord.Pending, session.playlists.append(p.id, listOf("song-2")), "subsequent add must still work")
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-2"), p.entries)
    }

    @Test
    fun anAppendWhoseUnknownSongIsDroppedMarksItGoneForSearchAndReportsTheCount() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        val cache = session.reader.cache
        val staleTrack = CacheTrackRecord(
            rawId = "song-stale",
            title = "Call Me",
            albumRawId = "album-old",
            albumTitle = "Old Album",
            credits = listOf(CacheCredit(CreditRole.Artist, "Artist", "artist-1")),
            discNumber = 1,
            trackNumber = 2,
            durationMilliseconds = 180_000L,
            sourceContainer = null,
            artworkKey = null,
            userState = CacheUserState(),
        )
        cache.writeEntities(CacheWriteStamp(cache.issue(), cache.now(), null), CacheEntitySource.Search, CacheEntities(tracks = listOf(staleTrack)))
        val searchPubs = mutableListOf<LibrarySearchPublication>()
        val search = session.openSearch { searchPubs += it }
        search.updateQuery("Call Me")
        assertTrue(searchPubs.last().rows.any { it.item.id.rawId == "song-stale" }, "stale cached track starts visible in Search")

        session.playlists.append(p.id, listOf("song-2", "song-stale"))
        advanceUntilIdle()

        assertEquals(listOf("song-1", "song-2"), p.entries, "known song lands even when another is unknown")
        assertEquals(
            PlaylistEditOutcome.Diverged(p.id, PlaylistRowKind.Entries, listOf("song-1", "song-2"), listOf("song-1", "song-2", "song-stale"), droppedCount = 1),
            env.outcomes.last(),
        )
        assertEquals(true, cache.track("song-stale")?.row?.gone, "dropped track is marked gone in cache")
        assertTrue(searchPubs.last().rows.none { it.item.id.rawId == "song-stale" }, "open Search stops offering the dropped track")
        assertTrue(SeenCacheSearch(cache).search("Call Me").items.none { it.id.rawId == "song-stale" }, "future Search stops offering the dropped track")
        search.close()
    }

    /** A track this device saw in an earlier search, whose id the server no longer knows. */
    private fun seedStaleTrack(cache: BoundSeenCache, rawId: String = "song-stale") = cache.writeEntities(
        CacheWriteStamp(cache.issue(), cache.now(), null), CacheEntitySource.Search,
        CacheEntities(
            tracks = listOf(
                CacheTrackRecord(
                    rawId = rawId, title = "Call Me", albumRawId = "album-old", albumTitle = "Old Album",
                    credits = listOf(CacheCredit(CreditRole.Artist, "Artist", "artist-1")), discNumber = 1, trackNumber = 2,
                    durationMilliseconds = 180_000L, sourceContainer = null, artworkKey = null, userState = CacheUserState(),
                ),
            ),
        ),
    )

    @Test
    fun aDroppedSongFoundOnlyOnARetryStillGetsTheNoticeAndTheGoneMark() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        val cache = session.reader.cache
        seedStaleTrack(cache)
        // The append lands, less the id the server does not know, and its answer is lost.
        env.server.applyThenLose += "updatePlaylist"
        session.playlists.append(p.id, listOf("song-2", "song-stale"))
        advanceUntilIdle()
        assertEquals(1L, session.playlists.pendingCount(), "a lost answer stays pending")
        env.server.applyThenLose.clear()
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-2"), p.entries)
        assertEquals(
            PlaylistEditOutcome.Diverged(p.id, PlaylistRowKind.Entries, listOf("song-1", "song-2"), listOf("song-1", "song-2", "song-stale"), droppedCount = 1),
            env.outcomes.last(),
        )
        assertEquals(true, cache.track("song-stale")?.row?.gone, "the dropped track is marked gone on the retry too")
        assertEquals(1, env.server.count("updatePlaylist"), "nothing sent again")
    }

    @Test
    fun aWholeListInDoubtThatLandedLessADroppedSongGetsTheNoticeAndTheGoneMark() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        val cache = session.reader.cache
        seedStaleTrack(cache)
        env.server.applyThenLose += "createPlaylist"
        session.playlists.insert(p.id, listOf("song-stale", "song-3"), 0, detail.last.items.map { it.rawId })
        advanceUntilIdle()
        env.server.applyThenLose.clear()
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals(listOf("song-3", "song-1", "song-2"), p.entries)
        assertEquals(1, env.server.count("createPlaylist"), "the re-read showed it landed: nothing sent again")
        val outcome = assertIs<PlaylistEditOutcome.Diverged>(env.outcomes.last())
        assertEquals(1, outcome.droppedCount)
        assertEquals(true, cache.track("song-stale")?.row?.gone)
    }

    @Test
    fun aWholeListWriteWhoseNewSongIsDroppedMarksItGoneAndReportsTheCount() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        val cache = session.reader.cache
        seedStaleTrack(cache)
        session.playlists.insert(p.id, listOf("song-stale", "song-3"), 1, detail.last.items.map { it.rawId })
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-3", "song-2"), p.entries)
        assertEquals(
            PlaylistEditOutcome.Diverged(p.id, PlaylistRowKind.Entries, listOf("song-1", "song-3", "song-2"), listOf("song-1", "song-stale", "song-3", "song-2"), droppedCount = 1),
            env.outcomes.last(),
        )
        assertEquals(true, cache.track("song-stale")?.row?.gone)
    }

    @Test
    fun aWholeListWriteWithAHeaderChangedElsewhereMarksNothingGone() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        val cache = session.reader.cache
        seedStaleTrack(cache)
        // Another client renames the playlist as this write arrives: the read-back can't vouch for a drop.
        env.server.beforeWrite = { if (it.endpoint == "createPlaylist") p.name = "Renamed elsewhere" }
        session.playlists.insert(p.id, listOf("song-stale"), 0, detail.last.items.map { it.rawId })
        advanceUntilIdle()
        val outcome = assertIs<PlaylistEditOutcome.Diverged>(env.outcomes.last())
        assertEquals(0, outcome.droppedCount)
        assertEquals(false, cache.track("song-stale")?.row?.gone, "nothing is marked gone on a list another client also changed")
    }

    @Test
    fun aCreateWhoseSongIsDroppedMarksItGoneAndReportsTheCount() = playlistTest { env ->
        val session = env.session()
        val cache = session.reader.cache
        seedStaleTrack(cache)
        session.playlists.create("New", listOf("song-1", "song-stale"))
        advanceUntilIdle()
        val made = env.server.playlists.single()
        assertEquals(listOf("song-1"), made.entries)
        assertEquals(
            PlaylistEditOutcome.Diverged(made.id, PlaylistRowKind.Create, listOf("song-1"), listOf("song-1", "song-stale"), droppedCount = 1),
            env.outcomes.last(),
        )
        assertEquals(true, cache.track("song-stale")?.row?.gone)
    }

    @Test
    fun aWriteStep70ForAPlaylistDeletedSinceTheReadMarksItGoneAfterOneRead() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        // Another client deletes the playlist between this device's read and its write.
        env.server.beforeWrite = { if (it.endpoint == "updatePlaylist") env.server.playlists -= p }
        session.playlists.append(p.id, listOf("song-2"))
        advanceUntilIdle()
        assertIs<PlaylistEditOutcome.NotSaved>(env.outcomes.last())
        assertEquals(true, session.reader.cache.playlist(p.id)?.row?.gone, "one more read settles that the playlist is gone")
        assertEquals(LibraryItemsState.Unavailable, detail.last.itemsState)
    }

    // ---- At least once -----------------------------------------------------------------------------------

    @Test
    fun aReplaceWhoseAnswerWasLostIsNotWrittenTwice() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.applyThenLose += "createPlaylist"
        session.playlists.move(p.id, 1, 0, detail.last.items.map { it.rawId })
        advanceUntilIdle()
        assertEquals(listOf("song-2", "song-1"), p.entries)
        assertEquals(1L, session.playlists.pendingCount(), "a lost answer stays pending")
        env.server.applyThenLose.clear()
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals(listOf("createPlaylist"), env.server.writes().map { it.endpoint }, "the re-read showed it landed: nothing sent again")
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun anAppendWhoseAnswerWasLostIsNotAppendedTwice() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.applyThenLose += "updatePlaylist"
        session.playlists.append(p.id, listOf("song-2"))
        advanceUntilIdle()
        p.entries.add(0, "song-9") // another client meanwhile, so the whole-list check cannot decide it
        env.server.applyThenLose.clear()
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals(listOf("song-9", "song-1", "song-2"), p.entries)
        assertEquals(1, env.server.count("updatePlaylist"))
    }

    @Test
    fun anotherAppendAfterALostReplyDoesNotRepeatOurSongs() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.applyThenLose += "updatePlaylist"
        session.playlists.append(p.id, listOf("song-2", "song-2"))
        advanceUntilIdle()
        p.entries.add("song-3")
        env.server.applyThenLose.clear()
        session.playlists.flush()
        assertEquals(1, env.server.count("updatePlaylist"))
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun replacingAnAdditionAfterALostReplyKeepsTheNewSong() = playlistTest { env ->
        env.server.identifiesEntries = true
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.applyThenLose += "updatePlaylist"
        session.playlists.append(p.id, listOf("song-2"))
        advanceUntilIdle()
        assertEquals(listOf("song-1", "song-2"), p.entries)
        session.setOnline(false)
        session.playlists.remove(p.id, setOf(1), detail.last.playlistEditKeys())
        session.playlists.append(p.id, listOf("song-3"))
        env.server.applyThenLose.clear()
        session.setOnline(true)
        session.playlists.flush()
        assertEquals(listOf("song-1", "song-3"), p.entries)
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
    }

    @Test
    fun undoAfterALostRemovalKeepsTheRestoredSongAndTheNextAddition() = playlistTest { env ->
        env.server.identifiesEntries = true
        val original = listOf("song-1", "song-2")
        val p = env.server.add("Mix", original)
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.applyThenLose += "updatePlaylist"
        val keys = detail.last.playlistEditKeys()
        session.playlists.remove(p.id, setOf(1), keys)
        advanceUntilIdle()
        assertEquals(listOf("song-1"), p.entries)
        session.setOnline(false)
        session.playlists.restore(p.id, setOf(1), original, keys)
        session.playlists.append(p.id, listOf("song-3"))
        env.server.applyThenLose.clear()
        session.setOnline(true)
        session.playlists.flush()
        assertEquals(original + "song-3", p.entries)
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last())
    }

    @Test
    fun editsSurviveLostRepliesAndReconnects() = playlistTest { env ->
        env.server.identifiesEntries = true
        val random = Random(28)
        val songs = mutableListOf("song-1", "song-1", "song-2")
        val p = env.server.add("Mix", songs)
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.setOnline(false)
        val editor = session.playlists
        repeat(300) { step ->
            val view = detail.last.playlistEditKeys()
            val at = if (songs.isEmpty()) 0 else random.nextInt(songs.size)
            val song = "song-${random.nextInt(1, 8)}"
            when (if (songs.isEmpty()) 0 else random.nextInt(5)) {
                0 -> {
                    editor.append(p.id, listOf(song))
                    songs += song
                }
                1 -> {
                    editor.insert(p.id, listOf(song), at, view)
                    songs.add(at, song)
                }
                2 -> if (songs.size > 1) {
                    val to = (at + random.nextInt(1, songs.size)) % songs.size
                    editor.move(p.id, at, to, view)
                    songs.add(to, songs.removeAt(at))
                }
                else -> {
                    editor.remove(p.id, setOf(at), view)
                    songs.removeAt(at)
                }
            }
            assertEquals(songs, detail.last.items.map { it.rawId }, "edit $step")
            val keys = detail.last.playlistEditKeys()
            val loss = if (step == 299) 0 else random.nextInt(5)
            if (loss == 4) return@repeat
            for (endpoint in listOf("createPlaylist", "updatePlaylist")) {
                if (loss == 1) env.server.failWithError[endpoint] = DomainError.Transport.Timeout
                if (loss == 2) env.server.applyThenLose += endpoint
            }
            session.setOnline(true)
            editor.flush()
            advanceUntilIdle()
            session.setOnline(false)
            env.server.failWithError.clear()
            env.server.applyThenLose.clear()
            if (loss != 1) {
                assertEquals(songs, p.entries, "send $step")
                val actual = p.entryIds
                keys.forEachIndexed { i, key ->
                    if (key.startsWith("entry:")) assertEquals(key, "entry:${actual[i]}", "copy $i at $step")
                }
            }
            if (loss == 0 || loss == 3) assertEquals(0L, editor.pendingCount(), "reconnect $step")
        }
        assertEquals(songs, p.entries)
        assertTrue(env.outcomes.none { it is PlaylistEditOutcome.ChangedElsewhere || it is PlaylistEditOutcome.Diverged })
    }

    @Test
    fun anAppendAfterAnAppendInDoubtSendsOnlyTheRest() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.applyThenLose += "updatePlaylist"
        session.playlists.append(p.id, listOf("song-2"))
        advanceUntilIdle()
        env.server.applyThenLose.clear()
        session.setOnline(false)
        session.playlists.append(p.id, listOf("song-3"))
        session.setOnline(true)
        session.playlists.flush()
        assertEquals(listOf("song-1", "song-2", "song-3"), p.entries, "the landed song-2 is not appended again")
        assertEquals(listOf("songIdToAdd" to "song-3"), env.server.writes().last().parameters.drop(1))
    }

    @Test
    fun aWholeListInDoubtIsRecognisedAsThisDevicesOwnAfterALaterEdit() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2", "song-3"))
        val session = env.session()
        val detail = env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        env.server.applyThenLose += "createPlaylist"
        session.playlists.move(p.id, 2, 0, detail.last.items.map { it.rawId })
        advanceUntilIdle()
        assertEquals(listOf("song-3", "song-1", "song-2"), p.entries, "the first write landed; its answer did not")
        env.server.applyThenLose.clear()
        session.setOnline(false)
        session.playlists.move(p.id, 2, 0, detail.last.items.map { it.rawId })
        // A later send that provably never arrived must not erase the record of the one in doubt.
        env.server.failWithError["createPlaylist"] = DomainError.Transport.Unreachable
        session.setOnline(true)
        assertEquals(DomainError.Transport.Unreachable, session.playlists.flush().stoppedBy)
        env.server.failWithError.clear()
        session.playlists.flush()
        assertEquals(listOf("song-2", "song-3", "song-1"), p.entries)
        assertEquals(PlaylistEditOutcome.Saved(p.id, PlaylistRowKind.Entries), env.outcomes.last(), "not mistaken for another client's change")
    }

    @Test
    fun aCreateWhoseAnswerWasLostIsFoundNotDuplicated() = playlistTest { env ->
        val session = env.session()
        env.server.applyThenLose += "createPlaylist"
        val localId = assertNotNull(session.playlists.create("Once", listOf("song-1")).localId)
        advanceUntilIdle()
        assertEquals(1, env.server.playlists.size)
        env.server.applyThenLose.clear()
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals(1, env.server.playlists.size, "the lost create was found, not sent again")
        assertEquals(1, env.server.count("createPlaylist"))
        assertEquals(PlaylistEditOutcome.Created(localId, env.server.playlists.single().id), env.outcomes.last())
    }

    @Test
    fun anUnreachableServerStopsTheFlushAndKeepsEverything() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1"))
        val session = env.session()
        env.open(session, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        session.setOnline(false)
        session.playlists.rename(p.id, "A")
        session.playlists.append(p.id, listOf("song-2"))
        env.server.failWithError["updatePlaylist"] = DomainError.Transport.Unreachable
        session.setOnline(true)
        val report = session.playlists.flush()
        assertEquals(DomainError.Transport.Unreachable, report.stoppedBy)
        assertEquals(2, report.stillPending)
        env.server.failWithError.clear()
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals("A", p.name)
        assertEquals(listOf("song-1", "song-2"), p.entries)
    }

    @Test
    fun queuedEditsSurviveARelaunch() = playlistTest { env ->
        val p = env.server.add("Mix", listOf("song-1", "song-2"))
        val first = env.session()
        val detail = env.open(first, LibraryQuery.Playlist(p.id))
        advanceUntilIdle()
        first.setOnline(false)
        first.playlists.move(p.id, 1, 0, detail.last.items.map { it.rawId })
        detail.handle.close()
        val second = env.session()
        val reopened = env.open(second, LibraryQuery.Playlist(p.id))
        assertEquals(listOf("song-2", "song-1"), reopened.last.items.map { it.rawId }, "the overlay is durable")
        second.reader.reconnect()
        advanceUntilIdle()
        assertEquals(listOf("song-2", "song-1"), p.entries)
    }

    @Test
    fun favouritesIgnorePlaylistRowsInTheSharedOutbox() = playlistTest { env ->
        val session = env.session()
        session.setOnline(false)
        session.playlists.create("Shared")
        assertEquals(0L, session.favourites.pendingCount())
        assertEquals(1L, session.playlists.pendingCount())
    }

    @Test
    fun aPrivateChangeAfterAnInterruptedCreateFollowUpIsNotMadePublic() = playlistTest { env ->
        val session = env.session()
        env.server.failWithError["updatePlaylist"] = DomainError.Transport.Unreachable
        env.server.failWithError["getPlaylist"] = DomainError.Transport.Unreachable
        val localId = assertNotNull(session.playlists.create("Mix", listOf("song-1"), comment = "Draft", isPublic = true).localId)
        advanceUntilIdle()
        assertEquals(1, env.server.playlists.size)
        val created = env.server.playlists.single()
        assertEquals(false, created.isPublic)

        session.setOnline(false)
        assertEquals(PlaylistEditRecord.Pending, session.playlists.setPublic(localId, false))
        env.server.failWithError.clear()
        session.setOnline(true)
        session.playlists.flush()
        advanceUntilIdle()
        assertEquals(false, created.isPublic, "the later private choice must not be overwritten")
        assertEquals("Draft", created.comment)
        assertEquals(0L, session.playlists.pendingCount())
    }

    @Test
    fun aLongNewPlaylistAppendsRemainingSongsWhenOneInTheFirstPartIsGone() = playlistTest { env ->
        val session = env.session(formPost = false)
        val songs = (1..600).map { "song-$it" }
        env.server.songs -= "song-5"
        assertNotNull(session.playlists.create("Long", songs).localId)
        advanceUntilIdle()
        val created = env.server.playlists.single()
        assertEquals(songs - "song-5", created.entries)
        assertEquals(1, env.server.count("createPlaylist"))
        assertTrue(env.server.count("updatePlaylist") >= 1)
        assertTrue(env.outcomes.none { it is PlaylistEditOutcome.NotSaved })
        assertEquals(0L, session.playlists.pendingCount())
    }
}

// ---- Harness -------------------------------------------------------------------------------------------

internal class PlaylistEnv(
    val server: FakePlaylistServer,
    internal val database: DulcetDatabaseStore,
    private val store: SeenCacheStore,
    private val scope: CoroutineScope,
    val clock: ManualWallClock,
    val driver: app.cash.sqldelight.db.SqlDriver,
) {
    val outcomes = mutableListOf<PlaylistEditOutcome>()

    fun session(
        formPost: Boolean = true,
        config: LibraryReaderConfig = LibraryReaderConfig(lookAheadMaxPerViewport = 0),
        downloads: DownloadedTrackSource = DownloadedTrackSource.None,
    ): LibraryReaderSession = LibraryReaderSession(
        database = database.database,
        cache = store.bind(BINDING),
        transport = server,
        scope = scope,
        config = config,
        downloads = downloads,
        formPost = formPost, foreground = false,
    ).also { it.playlists.addOutcomeListener(outcomes::add) }

    class Opened(val handle: LibraryWindowHandle, val all: MutableList<Seen>) {
        data class Seen(val value: LibraryPublication, val requestsIssued: Int)

        val last: LibraryPublication get() = all.last().value
    }

    fun open(session: LibraryReaderSession, query: LibraryQuery): Opened {
        val all = mutableListOf<Opened.Seen>()
        val handle = session.reader.open(query) { all += Opened.Seen(it, server.log.size) }
        return Opened(handle, all)
    }

    companion object {
        val BINDING = CacheBinding("server:playlists", "https://music.example", "listener")
    }
}

/** [serverUser] is the account as the server names it; the device signs in as "listener". */
internal fun playlistTest(serverUser: String = "listener", block: suspend TestScope.(PlaylistEnv) -> Unit) = runTest {
    val driver = createTestDriver()
    val scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob())
    try {
        val database = DulcetDatabaseStore.open(driver)
        val clock = ManualWallClock(now = 3_000_000)
        // The device and the server share one clock here unless a test skews it (§18.6).
        val server = FakePlaylistServer(user = serverUser, now = { clock.now })
        block(PlaylistEnv(server, database, SeenCacheStore(database, clock), scope, clock, driver))
    } finally {
        scope.cancel()
        driver.close()
    }
}

internal fun LibraryPublication.playlist(rawId: String): LibraryItem.Playlist =
    items.filterIsInstance<LibraryItem.Playlist>().first { it.rawId == rawId }
