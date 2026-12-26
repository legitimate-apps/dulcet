package com.legitimateapps.dulcet.core

import okio.FileSystem
import okio.Path.Companion.toPath
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OfflineLibraryPolicyTest {
    @Test fun automaticRemovalAndDisabledSettingNeverDeleteExplicitOwnership() = fixture { engine, policy ->
        policy.setAutomaticDownloadsEnabled("a", true)
        val explicit = engine.enqueue(request("explicit"))
        val auto = request("automatic")
        policy.reconcileAutomaticDownloads("a", listOf(AutomaticDownloadMember(auto, 1), AutomaticDownloadMember(request("explicit"), 2)))
        val removed = policy.reconcileAutomaticDownloads("a", emptyList()).removed
        assertEquals(listOf(auto.identity), removed.map { it.identity })
        assertNotNull(engine.record(explicit.identity))
        policy.setAutomaticDownloadsEnabled("a", false)
        assertNotNull(engine.record(explicit.identity))
    }

    @Test fun whatWasAskedForGoesBesideAsManySongsAsMayComeByThemselves() = fixture { engine, policy ->
        policy.setAutomaticDownloadsEnabled("a", true)
        policy.reconcileAutomaticDownloads("a", listOf("one", "two", "three").map { AutomaticDownloadMember(request(it), 1) })
        val pace = context().copy(freeSpace = DownloadFreeSpace(Long.MAX_VALUE, Long.MAX_VALUE), maximumAutomaticAtOnce = 2)
        repeat(2) { assertIs<DownloadScheduleResult.Start>(engine.schedule(pace)) }
        assertEquals(DownloadScheduleResult.EnoughAtOnce, engine.schedule(pace))
        engine.enqueue(request("asked"))
        assertEquals("asked", assertIs<DownloadScheduleResult.Start>(engine.schedule(pace)).record.identity.rawId)
        assertEquals(2, engine.automaticOnTheirWay("a").size)
        assertEquals(DownloadScheduleResult.EnoughAtOnce, engine.schedule(pace))
        // Download Now on a playlist that is kept by itself, on mobile data or not.
        assertIs<DownloadScheduleResult.Start>(engine.schedule(pace, { true }, { false }, { it.state != DownloadState.Downloading }))
    }

    @Test fun whatTurningOffSaysItRemovesIsWhatItRemoves() = fixture { engine, policy ->
        policy.setAutomaticDownloadsEnabled("a", true)
        val songs = listOf("asked", "first", "second").onEachIndexed { at, id -> cache(policy, id, at + 1L) }
        engine.enqueue(request("asked"))
        policy.reconcileAutomaticDownloads("a", songs.map { AutomaticDownloadMember(request(it), 1) })
        val said = policy.stats("a")
        val removed = policy.setAutomaticDownloadsEnabled("a", false).removed
        assertEquals(setOf("first", "second"), removed.map { it.identity.rawId }.toSet())
        assertEquals(removed.size, said.automaticOnlyCount)
        assertEquals(removed.sumOf { it.fileSizeBytes }, said.automaticOnlyBytes)
        assertNotNull(engine.record(request("asked").identity))
    }

    @Test fun newestAutomaticAdditionMovesAheadOfPreviouslyQueuedSongs() = fixture { engine, policy ->
        policy.setAutomaticDownloadsEnabled("a", true)
        val old = AutomaticDownloadMember(request("old"), 1)
        policy.reconcileAutomaticDownloads("a", listOf(old))
        policy.reconcileAutomaticDownloads("a", listOf(old, AutomaticDownloadMember(request("new"), 2)))
        assertEquals("new", assertIs<DownloadScheduleResult.Start>(engine.schedule(context())).record.identity.rawId)
    }

    @Test fun savedLibraryCannotCreateNewTransfersBeforeContactIsPermittedButCanReleaseOwnership() = fixture { engine, policy ->
        val existing = AutomaticDownloadMember(request("already-queued"), 1)
        val fresh = AutomaticDownloadMember(request("new-library-member"), 2)
        policy.reconcileAutomaticDownloads("a", listOf(existing))
        val explicit = engine.enqueue(request("explicit"))
        val beforeContact = policy.reconcileAutomaticDownloads("a", listOf(existing, fresh), allowNewDownloads = false)
        assertTrue(beforeContact.queued.isEmpty())
        assertNull(engine.record(fresh.request.identity))
        assertNotNull(engine.record(existing.request.identity))
        // Previously queued work keeps the existing launch recovery exception.
        assertEquals(explicit.identity, assertIs<DownloadScheduleResult.Start>(engine.schedule(context())).record.identity)
        assertEquals(existing.request.identity, assertIs<DownloadScheduleResult.Start>(engine.schedule(context())).record.identity)
        val released = policy.reconcileAutomaticDownloads("a", listOf(fresh), allowNewDownloads = false)
        assertEquals(listOf(existing.request.identity), released.removed.map { it.identity })
        assertNotNull(engine.record(explicit.identity))
        assertNull(engine.record(fresh.request.identity))
        policy.reconcileAutomaticDownloads("a", listOf(fresh), allowNewDownloads = true)
        assertNotNull(engine.record(fresh.request.identity))
        policy.setAutomaticDownloadsEnabled("a", false)
        assertNull(engine.record(fresh.request.identity))
        assertNotNull(engine.record(explicit.identity))
    }

    @Test fun incompleteAlbumExpansionCannotDeleteExistingAutomaticDownloads() = fixture { engine, policy ->
        policy.setAutomaticDownloadsEnabled("a", true)
        policy.reconcileAutomaticDownloads("a", listOf(AutomaticDownloadMember(request("kept"), 1)))
        assertTrue(policy.reconcileAutomaticDownloads("a", emptyList(), membershipComplete = false).removed.isEmpty())
        assertNotNull(engine.record(request("kept").identity))
    }

    @Test fun streamCachePromotesActualBytesAndNeverBecomesAnExplicitDownloadedItem() = fixture { engine, policy ->
        val write = assertNotNull(policy.beginCacheWrite(request("cached", AUDIO.size.toLong()), 200))
        assertTrue(policy.appendCacheWrite(write.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(write.writeId, metadata(), 10))
        val result = assertIs<OfflinePlaybackPlanResult.Available>(policy.offlinePlaybackPlan("a", "cached", 11))
        assertEquals(AUDIO.size.toLong(), result.plan.exactByteLength)
        assertEquals(AUDIO.size.toLong(), policy.stats("a").cacheBytes)
        assertEquals(0, policy.stats("a").downloadBytes)
        assertIs<DownloadScheduleResult.NothingQueued>(engine.schedule(context()))
    }

    @Test fun partialRangesAndSeekHolesCannotPromote() = fixture { engine, policy ->
        assertNull(policy.beginCacheWrite(request("range-no-total"), 206))
        val tail = assertNotNull(policy.beginCacheWrite(request("range-offset", 6), 206, 3))
        assertTrue(policy.appendCacheWrite(tail.writeId, AUDIO.copyOfRange(3, 6), 3))
        assertFalse(policy.isCacheWriteComplete(tail.writeId))
        assertIs<DownloadPromotionResult.Rejected>(policy.finishCacheWrite(tail.writeId, metadata(), 10))
        val partial = assertNotNull(policy.beginCacheWrite(request("partial", 100), 206))
        assertTrue(policy.appendCacheWrite(partial.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Rejected>(policy.finishCacheWrite(partial.writeId, metadata(), 10))
        assertNull(engine.record(request("partial").identity))
        val seek = assertNotNull(policy.beginCacheWrite(request("seek", 100), 206))
        assertTrue(policy.appendCacheWrite(seek.writeId, AUDIO, 50))
        assertFalse(policy.isCacheWriteComplete(seek.writeId))
        assertIs<DownloadPromotionResult.Rejected>(policy.finishCacheWrite(seek.writeId, metadata(), 10))
        assertNull(engine.record(request("seek").identity))
        val unknown = assertNotNull(policy.beginCacheWrite(request("unknown"), 200))
        assertFalse(policy.appendCacheWrite(unknown.writeId, AUDIO, 1))
    }

    @Test fun lruEvictsOnlyUnprotectedCacheAndRespectsAccountAndDiskBudget() = fixture { engine, policy ->
        policy.setCacheBudgetBytes("a", AUDIO.size.toLong() * 2)
        engine.enqueue(request("explicit"))
        cache(policy, "old", 1)
        cache(policy, "recent", 2)
        policy.setProtectedIdentities(setOf(request("old").identity))
        cache(policy, "next", 3)
        assertNotNull(engine.record(request("old").identity))
        assertNull(engine.record(request("recent").identity))
        assertNotNull(engine.record(request("explicit").identity))
        assertEquals(AUDIO.size.toLong() * 2, policy.stats("a").cacheBytes)
        assertNull(policy.beginCacheWrite(request("oversized", 100), 200))
    }

    @Test fun cachedServerChangeIsStaleJustLikeDownload() = fixture { engine, policy ->
        cache(policy, "changed", 1)
        val result = engine.reconcileServerItem(request("changed").identity, DownloadServerSnapshot(1000, 99), 2)
        assertEquals(DownloadState.Stale, result?.state)
        assertIs<OfflinePlaybackPlanResult.Available>(policy.offlinePlaybackPlan("a", "changed", 3))
    }

    @Test fun protectedAutomaticRemovalRetriesAfterPlaybackReleasesIt() = fixture { engine, policy ->
        policy.setAutomaticDownloadsEnabled("a", true)
        policy.reconcileAutomaticDownloads("a", listOf(AutomaticDownloadMember(request("playing"), 1)))
        policy.setProtectedIdentities(setOf(request("playing").identity))
        policy.setAutomaticDownloadsEnabled("a", false)
        assertNotNull(engine.record(request("playing").identity))
        policy.setProtectedIdentities(emptySet())
        policy.reconcileAutomaticDownloads("a", emptyList())
        assertNull(engine.record(request("playing").identity))
    }

    @Test fun sharedProjectionExpandsAlbumsAndPendingPlaylistEditsAndRemovesOnlyFormerMembers() = fixtureDetailed { engine, policy, database ->
        val cache = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        fun stamp() = CacheWriteStamp(cache.issue(), 1, null)
        val albumSong = CacheTrackRecord("album-song", "album", "Album song", sourceContainer = AudioContainer.Mp3)
        val playlistSong = CacheTrackRecord("playlist-song", null, "Playlist song", sourceContainer = AudioContainer.Mp3)
        val replacement = CacheTrackRecord("replacement", null, "Replacement", sourceContainer = AudioContainer.Mp3)
        cache.writeAlbumDetail(stamp(), CacheAlbumRecord("album", "Album"), listOf(albumSong))
        val library = database.database.myLibraryQueries
        library.ensureState("a")
        library.upsertItem("a", "album", "album", 1, 1, cache.issue(), null)
        library.updateRead(null, 1, cache.issue(), 1, "a")
        fun list(key: String, members: List<CacheListMember>, entities: CacheEntities) {
            val write = stamp()
            cache.writeWholeList(write, CacheEntitySource.ListPage,
                CachedListState(key, null, null, 0, members.size, members.size, CacheCoverage.Complete, 1, 1, write.issueSeq), members, entities)
        }
        list(canonicalListKey("getPlaylists", emptyMap()), listOf(CacheListMember(CacheItemKind.Playlist, "playlist")),
            CacheEntities(playlists = listOf(CachePlaylistRecord("playlist", "Playlist"))))
        assertEquals(listOf("playlist"), policy.missingAutomaticDownloadPlaylistIds("a"))
        list(playlistDetailListKey("playlist"), listOf(CacheListMember(CacheItemKind.Track, "playlist-song")), CacheEntities(tracks = listOf(playlistSong)))
        cache.markPlaylistDetail(cache.issue(), "playlist")
        assertTrue(policy.missingAutomaticDownloadAlbumIds("a").isEmpty())
        assertTrue(policy.missingAutomaticDownloadPlaylistIds("a").isEmpty())
        policy.reconcileFromSeenCache("a", 1, 1)
        assertEquals(setOf("album-song", "playlist-song"), engine.records("a").map { it.identity.rawId }.toSet())
        cache.writeEntities(stamp(), CacheEntitySource.ListPage, CacheEntities(tracks = listOf(replacement)))
        PlaylistOutbox(database.database, cache).put(PendingPlaylistRow.Entries("playlist",
            listOf("playlist-song"), listOf("replacement"), emptyList(), false, 0, 1))
        policy.reconcileFromSeenCache("a", 1, 2)
        assertEquals(setOf("album-song", "replacement"), engine.records("a").map { it.identity.rawId }.toSet())
        assertNull(engine.record(DownloadIdentity("a", "playlist-song", "original")))
    }

    @Test fun unchangedLibraryReconcileWritesNothingAndThePlannerSaysSoOffItsOwnReads() = fixtureDetailed { engine, policy, database ->
        val cache = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        fun stamp() = CacheWriteStamp(cache.issue(), 1, null)
        cache.writeAlbumDetail(stamp(), CacheAlbumRecord("album", "Album"),
            listOf(CacheTrackRecord("one", "album", "One", sourceContainer = AudioContainer.Mp3),
                CacheTrackRecord("two", "album", "Two", sourceContainer = AudioContainer.Mp3)))
        val library = database.database.myLibraryQueries
        library.ensureState("a")
        library.upsertItem("a", "album", "album", 1, 1, cache.issue(), null)
        library.updateRead(null, 1, cache.issue(), 1, "a")
        // An empty, complete playlist index: membership is complete, so a removal can release.
        val index = stamp()
        cache.writeWholeList(index, CacheEntitySource.ListPage, CachedListState(canonicalListKey("getPlaylists", emptyMap()),
            null, null, 0, 0, 0, CacheCoverage.Complete, 1, 1, index.issueSeq), emptyList(), CacheEntities())
        // The trigger counts every row the reconcile writes to the retention table.
        database.driver.execute(null, "CREATE TABLE retention_writes (n INTEGER NOT NULL)", 0)
        database.driver.execute(null, "CREATE TRIGGER count_retention_writes AFTER INSERT ON offline_media_retention " +
            "BEGIN INSERT INTO retention_writes VALUES (1); END", 0)
        fun writes() = database.driver.executeQuery(null, "SELECT count(*) FROM retention_writes",
            { cursor -> cursor.next(); app.cash.sqldelight.db.QueryResult.Value(cursor.getLong(0)!!) }, 0).value
        val planner = OfflineLibraryReconcilePlanner(database.database)
        fun plan() = planner.plan("a", assertNotNull(engine.heldMediaBinding("a")).epoch, policy.protectedIdentities(), true)

        policy.settings("a")
        assertTrue(plan().needsReconcile)
        policy.reconcileFromSeenCache("a", 1, 1)
        assertEquals(setOf("one", "two"), engine.records("a").map { it.identity.rawId }.toSet())
        val queued = writes()
        assertTrue(queued > 0)
        // Nothing changed: the planner says so, and a reconcile run anyway writes no row.
        assertFalse(plan().needsReconcile)
        assertEquals(OfflineLibraryHydration(true, emptyList(), emptyList(), emptyList()), plan().hydration)
        policy.reconcileFromSeenCache("a", 1, 2)
        assertEquals(queued, writes())

        // A new song on a member album is a change, and so is the album leaving My Library.
        cache.writeAlbumDetail(stamp(), CacheAlbumRecord("album", "Album"),
            listOf(CacheTrackRecord("one", "album", "One", sourceContainer = AudioContainer.Mp3),
                CacheTrackRecord("two", "album", "Two", sourceContainer = AudioContainer.Mp3),
                CacheTrackRecord("three", "album", "Three", sourceContainer = AudioContainer.Mp3)))
        assertTrue(plan().needsReconcile)
        policy.reconcileFromSeenCache("a", 1, 3)
        assertTrue(writes() > queued)
        assertEquals(setOf("one", "two", "three"), engine.records("a").map { it.identity.rawId }.toSet())
        assertFalse(plan().needsReconcile)
        library.upsertItem("a", "album", "album", 0, 1, cache.issue(), null)
        assertTrue(plan().needsReconcile)
        policy.reconcileFromSeenCache("a", 1, 4)
        assertTrue(engine.records("a").isEmpty())
        assertFalse(plan().needsReconcile)
    }

    @Test fun liveSourceSizeChangeStalesCachedRepresentationWithoutComparingItsTranscodedLength() = fixtureDetailed { engine, policy, database ->
        val cache = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        fun write(size: Long) = cache.writeEntities(CacheWriteStamp(cache.issue(), 1, null), CacheEntitySource.Detail,
            CacheEntities(tracks = listOf(CacheTrackRecord("live", null, "Live", durationMilliseconds = 1000,
                sourceContainer = AudioContainer.Mp3, sourceSizeBytes = size))))
        write(100)
        val request = request("live", AUDIO.size.toLong()).copy(serverSnapshot = DownloadServerSnapshot(1000, null))
        val writer = assertNotNull(policy.beginCacheWrite(request, 200))
        assertTrue(policy.appendCacheWrite(writer.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(writer.writeId, metadata(), 1))
        assertEquals(100, engine.record(request.identity)?.serverSnapshot?.sizeBytes)
        write(100)
        assertEquals(DownloadState.Complete, engine.record(request.identity)?.state)
        write(101)
        assertEquals(DownloadState.Stale, engine.record(request.identity)?.state)
    }

    @Test fun corePinsRetainedMetadataUntilTheFinalRepresentationIsRemoved() = fixtureDetailed { engine, _, database ->
        val original = request("pinned")
        val alternate = original.copy(identity = original.identity.copy(transcodeProfile = "stream:mp3"))
        engine.enqueue(original)
        engine.enqueue(alternate)
        fun pins() = database.database.seenCacheQueries.selectPins("a").executeAsList().count { it.raw_id == "pinned" && it.reason == "download" }
        assertEquals(1, pins())
        engine.remove(original.identity)
        assertEquals(1, pins())
        engine.remove(alternate.identity)
        assertEquals(0, pins())
    }

    @Test fun interruptedCacheTombstoneCanBeRebuiltWithoutSchedulingADownload() = fixtureDetailed { engine, policy, database ->
        val interrupted = request("interrupted", AUDIO.size.toLong())
        val writer = assertNotNull(policy.beginCacheWrite(interrupted, 200))
        assertTrue(policy.appendCacheWrite(writer.writeId, AUDIO.copyOfRange(0, 3), 0))
        // Emulate process loss after the sink closes but before any terminal response.
        policy.close()
        val tombstone = engine.enqueueRetained(interrupted, explicit = false)
        database.database.downloadsQueries.markDownloadInterrupted(tombstone.downloadId.value)
        assertIs<DownloadScheduleResult.NothingQueued>(engine.schedule(context()))
        val retry = assertNotNull(policy.beginCacheWrite(interrupted, 200))
        assertTrue(policy.appendCacheWrite(retry.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(retry.writeId, metadata(), 2))
    }

    @Test fun cacheStalenessSurvivesLaunchRecoveryOfAnExistingValidFile() = fixtureDetailed { engine, policy, database ->
        cache(policy, "stale-relaunch", 1)
        engine.reconcileServerItem(request("stale-relaunch").identity, DownloadServerSnapshot(2000, 99), 2)
        val relaunched = DownloadPolicyEngine(database.database, engine.files)
        relaunched.reconcile(emptyList(), mapOf("a" to 1L))
        assertEquals(DownloadState.Stale, relaunched.record(request("stale-relaunch").identity)?.state)
    }

    @Test fun schedulingADownloadEvictsOrdinaryCacheBeforeReportingDiskPressure() = fixture { engine, policy ->
        cache(policy, "evictable", 1)
        val explicit = engine.enqueue(request("priority", AUDIO.size.toLong()))
        val result = assertIs<DownloadScheduleResult.Start>(engine.schedule(context().copy(diskBudgetBytes = AUDIO.size.toLong())))
        assertEquals(explicit.downloadId, result.record.downloadId)
        assertNull(engine.record(request("evictable").identity))
    }

    @Test fun whatIsOverTheBudgetLeavesTheCacheTooAndNothingDoesWhereThatIsNotEnough() = fixture { engine, policy ->
        val song = AUDIO.size.toLong()
        cache(policy, "first", 1)
        cache(policy, "second", 2)
        engine.enqueue(request("wanted", song))
        assertIs<DownloadScheduleResult.DiskBudgetExceeded>(engine.schedule(context().copy(diskBudgetBytes = song - 1)))
        assertEquals(song * 2, policy.stats("a").cacheBytes)
        assertIs<DownloadScheduleResult.Start>(engine.schedule(context().copy(diskBudgetBytes = song)))
        assertEquals(0, policy.stats("a").cacheBytes)
    }

    @Test fun aFullDeviceHoldsWhatLoadsByItselfAndLetsWhatWasAskedForGoFirst() = fixture { engine, policy ->
        fun free(automatic: Long, requested: Long) =
            engine.schedule(context().copy(diskBudgetBytes = 1_000, freeSpace = DownloadFreeSpace(automatic, requested)))
        policy.reconcileAutomaticDownloads("a", listOf("one", "two", "three").map { AutomaticDownloadMember(request(it, 300), 1) })
        assertEquals(DownloadScheduleResult.NotEnoughSpace, free(299, 5_000))
        assertIs<DownloadScheduleResult.Start>(free(500, 5_000))
        // The first is still on its way, so the same answer has no room for a second; more room has.
        assertEquals(DownloadScheduleResult.NotEnoughSpace, free(500, 5_000))
        assertIs<DownloadScheduleResult.Start>(free(600, 5_000))

        // Asked for: past the account's own limit, and ahead of the last automatic one.
        val large = engine.enqueue(request("large", 2_000))
        assertEquals(DownloadScheduleResult.NotEnoughSpace, free(5_000, 2_599))
        val small = engine.enqueue(request("small", 100))
        assertEquals(small.downloadId, assertIs<DownloadScheduleResult.Start>(free(5_000, 2_599)).record.downloadId)
        assertEquals(large.downloadId, assertIs<DownloadScheduleResult.Start>(free(5_000, 2_700)).record.downloadId)
        // What is on its way counts for the account's limit as well.
        assertEquals(DownloadScheduleResult.DiskBudgetExceeded, free(50_000, 50_000))
    }

    @Test fun schedulingCannotEvictAProtectedCacheFileToFitADownload() = fixture { engine, policy ->
        cache(policy, "protected", 1)
        policy.setProtectedIdentities(setOf(request("protected").identity))
        engine.enqueue(request("blocked", AUDIO.size.toLong()))
        assertIs<DownloadScheduleResult.DiskBudgetExceeded>(engine.schedule(context().copy(diskBudgetBytes = AUDIO.size.toLong())))
        assertNotNull(engine.record(request("protected").identity))
    }

    @Test fun launchPurgesInterruptedCacheRowsAndTheirPinsButKeepsExplicitAndCompletedMedia() = fixtureDetailed { engine, policy, database ->
        cache(policy, "complete-cache", 1)
        val interrupted = engine.enqueueRetained(request("orphan-cache"), explicit = false)
        database.database.downloadsQueries.markDownloadInterrupted(interrupted.downloadId.value)
        val explicit = engine.enqueue(request("explicit-partial"))
        val relaunched = DownloadPolicyEngine(database.database, engine.files)
        OfflineLibraryPolicy(database.database, relaunched)
        relaunched.reconcile(emptyList(), mapOf("a" to 1L))
        assertNull(relaunched.record(interrupted.identity))
        assertNotNull(relaunched.record(explicit.identity))
        assertNotNull(relaunched.record(request("complete-cache").identity))
        assertFalse(database.database.seenCacheQueries.selectPins("a").executeAsList().any { it.raw_id == "orphan-cache" })
    }

    @Test fun mp4TailThenHeaderThenOverlappingMiddlePromotesOnlyAfterFullCoverage() = fixture { engine, policy ->
        val mp4 = byteArrayOf(0, 0, 0, 24, 102, 116, 121, 112, 77, 52, 65, 32, 0, 0, 0, 0)
        val request = request("sparse-mp4", mp4.size.toLong()).copy(expectedContainer = AudioContainer.Mp4)
        val writer = assertNotNull(policy.beginCacheWrite(request, 206, 12))
        assertTrue(policy.appendCacheWrite(writer.writeId, mp4.copyOfRange(12, 16), 12))
        assertFalse(policy.isCacheWriteComplete(writer.writeId))
        assertTrue(policy.appendCacheWrite(writer.writeId, mp4.copyOfRange(0, 8), 0))
        assertFalse(policy.isCacheWriteComplete(writer.writeId))
        assertTrue(policy.appendCacheWrite(writer.writeId, mp4.copyOfRange(4, 14), 4))
        assertTrue(policy.isCacheWriteComplete(writer.writeId))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(writer.writeId,
            DownloadResponseMetadata("audio/mp4", PlaybackContentLength.Exact(mp4.size.toLong())), 2))
        val plan = assertIs<OfflinePlaybackPlanResult.Available>(policy.offlinePlaybackPlan("a", "sparse-mp4", 3)).plan
        val loaded = assertIs<OfflinePlaybackLoadResult.Audio>(engine.loadOffline(plan))
        kotlin.test.assertContentEquals(mp4, loaded.bytes)
    }

    @Test fun inFlightExactResourceReservesItsWholeBudgetBeforeAnyRangeArrives() = fixture { _, policy ->
        policy.setCacheBudgetBytes("a", 10)
        val first = assertNotNull(policy.beginCacheWrite(request("first", 10), 206, 9))
        assertNull(policy.beginCacheWrite(request("second", 1), 200))
        assertFalse(policy.appendCacheWrite(first.writeId, AUDIO, 9))
        assertNotNull(policy.beginCacheWrite(request("second", 1), 200))
    }

    @Test fun rangeArrivingDuringCoverReleaseRetriesOnTheSameWriterAndPreservesItsPrefix() = fixture { engine, policy ->
        val size = AUDIO.size.toLong()
        policy.setCacheBudgetBytes("a", 2 * size)
        cache(policy, "older", 1)
        val writer = assertNotNull(policy.beginCacheWrite(request("current", size), 206))
        val split = AUDIO.size / 2
        assertTrue(policy.appendCacheWrite(writer.writeId, AUDIO.copyOfRange(0, split), 0))

        // The older stream acquires its cover after the current writer reserved all its bytes.
        policy.planArtworkCache("a", 0, size + 1)
        assertTrue(policy.acknowledgeArtworkOwners("a", policy.artworkOwnershipRevision("a"), true))
        assertTrue(policy.trimCacheToBudget("a"))
        assertNull(engine.record(request("older").identity))
        assertTrue(policy.needsArtworkRefresh("a"))
        val range = AUDIO.copyOfRange(split, AUDIO.size)
        assertEquals(StreamCacheAppendResult.Deferred, policy.appendCacheRange(writer.writeId, range, split.toLong()))
        assertFalse(policy.isCacheWriteComplete(writer.writeId))

        // Disk released the old cover. Replaying this range is sufficient; the prefix is gone
        // from the playback transport and cannot be sent to a replacement writer.
        policy.planArtworkCache("a", 0, 0)
        assertTrue(policy.acknowledgeArtworkOwners("a", policy.artworkOwnershipRevision("a"), false))
        assertEquals(StreamCacheAppendResult.Written, policy.appendCacheRange(writer.writeId, range, split.toLong()),
            "a recoverable trim discarded the writer")
        assertTrue(policy.isCacheWriteComplete(writer.writeId))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(writer.writeId, metadata(), 2))
        val plan = assertIs<OfflinePlaybackPlanResult.Available>(policy.offlinePlaybackPlan("a", "current", 3)).plan
        kotlin.test.assertContentEquals(AUDIO, assertIs<OfflinePlaybackLoadResult.Audio>(engine.loadOffline(plan)).bytes)
    }

    @Test fun lateEvictableCoverWaitsForActualDiskUsageBeforeRejectingAReservedRange() {
        // null models a planner that could not report back, 0 an effective trim, and 1 an
        // evictable file the executor could not remove. An exact writer reserved the full size.
        for (reported in listOf(null, 0L, 1L)) fixture { engine, policy ->
            val size = AUDIO.size.toLong()
            policy.setCacheBudgetBytes("a", size)
            val writer = assertNotNull(policy.beginCacheWrite(request("current", size), 206))
            assertTrue(policy.appendCacheWrite(writer.writeId, AUDIO.copyOfRange(0, 3), 0))
            val range = AUDIO.copyOfRange(3, AUDIO.size)
            policy.planArtworkCache("a", 1, 0)
            assertFalse(policy.needsArtworkRefresh("a"), "there has been no audio victim")
            assertEquals(StreamCacheAppendResult.Deferred, policy.appendCacheRange(writer.writeId, range, 3))
            if (reported != null) {
                policy.planArtworkCache("a", reported, 0)
                assertTrue(policy.acknowledgeArtworkOwners("a", policy.artworkOwnershipRevision("a"), false))
            }
            val retry = policy.appendCacheRange(writer.writeId, range, 3)
            if (reported == 1L) {
                assertEquals(StreamCacheAppendResult.Rejected, retry)
                assertNull(engine.record(request("current").identity))
            } else {
                assertEquals(StreamCacheAppendResult.Written, retry)
                assertTrue(policy.isCacheWriteComplete(writer.writeId))
                policy.planArtworkCache("a", 0, 0)
                assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(writer.writeId, metadata(), 2))
                val plan = assertIs<OfflinePlaybackPlanResult.Available>(policy.offlinePlaybackPlan("a", "current", 3)).plan
                kotlin.test.assertContentEquals(AUDIO, assertIs<OfflinePlaybackLoadResult.Audio>(engine.loadOffline(plan)).bytes)
            }
        }
    }

    @Test fun growingRangeCannotSpendUnconfirmedSpaceOrDisplacePinnedArtwork() = fixture { engine, policy ->
        policy.setCacheBudgetBytes("a", AUDIO.size.toLong())
        val writer = assertNotNull(policy.beginCacheWrite(request("growing"), 200))
        assertTrue(policy.appendCacheWrite(writer.writeId, AUDIO.copyOfRange(0, 3), 0))
        val tail = AUDIO.copyOfRange(3, AUDIO.size)
        policy.planArtworkCache("a", 1, 0)
        repeat(2) {
            assertEquals(StreamCacheAppendResult.Deferred, policy.appendCacheRange(writer.writeId, tail, 3))
        }
        policy.planArtworkCache("a", 0, 1)
        assertTrue(policy.acknowledgeArtworkOwners("a", policy.artworkOwnershipRevision("a"), false))
        assertEquals(StreamCacheAppendResult.Rejected, policy.appendCacheRange(writer.writeId, tail, 3))
        assertNull(engine.record(request("growing").identity))
    }

    @Test fun artworkIsTrimmedBeforeMediaAndSharesTheSameCacheBudget() = fixture { engine, policy ->
        policy.setCacheBudgetBytes("a", AUDIO.size.toLong() * 2)
        cache(policy, "kept-stream", 1)
        val plan = policy.planArtworkCache("a", AUDIO.size.toLong(), 0, AUDIO.size.toLong())
        assertEquals(0, plan.targetEvictableBytes)
        // Until the executor reports artwork trimmed, media keeps its higher priority.
        assertNull(policy.beginCacheWrite(request("new-stream", AUDIO.size.toLong()), 200))
        assertNotNull(engine.record(request("kept-stream").identity))
        policy.planArtworkCache("a", 0, 0, AUDIO.size.toLong())
        cache(policy, "new-stream", 2)
        assertNotNull(engine.record(request("kept-stream").identity))
        assertEquals(0, policy.planArtworkCache("a", 0, 0).targetEvictableBytes)
    }

    @Test fun streamArtworkFollowsTheLifetimeOfTheCachedAudio() = fixtureDetailed { engine, policy, database ->
        val bound = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        bound.writeEntities(CacheWriteStamp(bound.issue(), 1, null), CacheEntitySource.Detail,
            CacheEntities(albums = listOf(CacheAlbumRecord("stream-album", "Album", artworkKey = "album-cover")),
                tracks = listOf(CacheTrackRecord("art-download", null, "Downloaded", sourceContainer = AudioContainer.Mp3, artworkKey = "download-cover"),
                CacheTrackRecord("art-stream", "stream-album", "Streamed", sourceContainer = AudioContainer.Mp3, artworkKey = "stream-cover"))))
        val row = engine.enqueue(request("art-download", AUDIO.size.toLong()))
        engine.writeCompletedTemporaryFile(row.downloadId, AUDIO)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId, metadata()))
        cache(policy, "art-stream", 1)
        val plan = policy.planArtworkCache("a", 10, 10)
        assertEquals(listOf("download-cover"), plan.protectedArtworkKeys)
        assertEquals(setOf("album-cover", "stream-cover"), plan.streamedArtworkKeys.toSet())
        policy.clearCache("a")
        assertTrue(policy.planArtworkCache("a", 0, 0).streamedArtworkKeys.isEmpty())
        assertEquals(listOf("download-cover"), policy.planArtworkCache("a", 0, 0).protectedArtworkKeys)
    }

    @Test fun cachedStreamRetainsADerivedAlbumCoverAndOnlyAnUnambiguousArtistsPhoto() = fixtureDetailed { _, policy, database ->
        val store = SeenCacheStore(database, SeenCacheWallClock { 1L })
        val bound = store.bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        val other = store.bind(CacheBinding("b", "http://127.0.0.2", "other"))
        other.writeEntities(CacheWriteStamp(other.issue(), 1, null), CacheEntitySource.Detail,
            CacheEntities(artists = listOf(CacheArtistRecord("other", "Artist", artworkKey = "another-account"))))
        bound.writeEntities(CacheWriteStamp(bound.issue(), 1, null), CacheEntitySource.Detail, CacheEntities(
            artists = listOf(CacheArtistRecord("artist", "Artist", artworkKey = "photo"),
                CacheArtistRecord("case", "ARTIST", artworkKey = "different-case")),
            albums = listOf(CacheAlbumRecord("legacy", "Album")),
            tracks = listOf(CacheTrackRecord("song", "legacy", "Song", credits = listOf(CacheCredit(CreditRole.Artist, "Artist", null))),
                CacheTrackRecord("sibling", "legacy", "Sibling", artworkKey = "derived"))))
        cache(policy, "song", 1)
        assertEquals(setOf("derived", "photo"), policy.planArtworkCache("a", 0, 0).streamedArtworkKeys.toSet())
        bound.writeEntities(CacheWriteStamp(bound.issue(), 2, null), CacheEntitySource.Detail,
            CacheEntities(artists = listOf(CacheArtistRecord("namesake", "Artist", artworkKey = "another-photo"))))
        assertEquals(setOf("derived"), policy.planArtworkCache("a", 0, 0).streamedArtworkKeys.toSet())
    }

    @Test fun metadataPressureKeepsStreamArtworkSourcesAndNameAmbiguityUntilAudioIsRemoved() = fixtureDetailed { _, policy, database ->
        val bound = SeenCacheStore(database, SeenCacheWallClock { 1L }, SeenCacheCeilings(1, 1, 1, 1))
            .bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        fun song(id: String, artist: String) = CacheTrackRecord(id, "legacy", id,
            credits = listOf(CacheCredit(CreditRole.Artist, artist, null)))
        bound.writeEntities(CacheWriteStamp(bound.issue(), 1, null), CacheEntitySource.Detail, CacheEntities(
            artists = listOf(CacheArtistRecord("artist", "Unique", artworkKey = "photo"),
                CacheArtistRecord("same-1", "Ambiguous", artworkKey = "wrong-1"),
                CacheArtistRecord("same-2", "Ambiguous", artworkKey = "wrong-2"),
                CacheArtistRecord("unrelated", "Other", artworkKey = "other")),
            albums = listOf(CacheAlbumRecord("legacy", "Album")),
            tracks = listOf(song("unique-credit", "Unique"), song("name-only", "Ambiguous"),
                CacheTrackRecord("sibling", "legacy", "Sibling", artworkKey = "derived"),
                CacheTrackRecord("unrelated", null, "Other", artworkKey = "other"))))
        cache(policy, "unique-credit", 1)
        cache(policy, "name-only", 2)
        val first = bound.evictIfNeeded()
        assertEquals(listOf("unrelated"), first.tracks)
        assertEquals(listOf("unrelated"), first.artists)
        assertEquals(setOf("derived", "photo"), policy.planArtworkCache("a", 0, 0).streamedArtworkKeys.toSet())

        policy.clearCache("a")
        val released = bound.evictIfNeeded()
        assertEquals(setOf("sibling", "unique-credit", "name-only"), released.tracks.toSet())
        assertEquals(setOf("artist", "same-1", "same-2"), released.artists.toSet())
    }

    @Test fun smallerBudgetRechecksSharedCoverOwnersBeforeEvictingTheNextStream() {
        for (shared in listOf(false, true)) fixtureDetailed { engine, policy, database ->
            val bound = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
            bound.writeEntities(CacheWriteStamp(bound.issue(), 1, null), CacheEntitySource.Detail, CacheEntities(tracks = listOf(
                CacheTrackRecord("older", null, "Older", sourceContainer = AudioContainer.Mp3, artworkKey = "cover"),
                CacheTrackRecord("newer", null, "Newer", sourceContainer = AudioContainer.Mp3, artworkKey = if (shared) "cover" else null),
            )))
            val size = AUDIO.size.toLong()
            cache(policy, "older", 1)
            cache(policy, "newer", 2)
            val revision = policy.artworkOwnershipRevision("a")
            policy.planArtworkCache("a", 0, size)
            assertTrue(policy.acknowledgeArtworkOwners("a", revision, retainsStreamArtwork = true))
            assertEquals(listOf("older"), policy.setCacheBudgetBytes("a", size).map { it.identity.rawId })
            assertTrue(policy.needsArtworkRefresh("a"))
            assertFalse(policy.acknowledgeArtworkOwners("a", revision, retainsStreamArtwork = false), "stale ownership read")
            assertFalse(policy.trimCacheToBudget("a"), "the next victim must wait for the disk trim")

            val remaining = policy.planArtworkCache("a", 0, size).streamedArtworkKeys
            assertEquals(shared, "cover" in remaining)
            val pinnedBytes = if (shared) size else 0
            val orphanBytes = size - pinnedBytes
            assertEquals(0, policy.planArtworkCache("a", orphanBytes, pinnedBytes).targetEvictableBytes)
            val acknowledged = policy.planArtworkCache("a", 0, pinnedBytes)
            assertTrue(policy.acknowledgeArtworkOwners("a", policy.artworkOwnershipRevision("a"), remaining.isNotEmpty()))
            assertEquals(shared, acknowledged.needsMediaTrim)
            assertEquals(shared, policy.trimCacheToBudget("a"))
            assertEquals(!shared, engine.record(request("newer").identity) != null)
        }
    }

    @Test fun prospectiveBudgetTrimsArtworkBeforePersistingBudgetOrEvictingStreamedMedia() = fixture { engine, policy ->
        policy.setCacheBudgetBytes("a", 18)
        cache(policy, "higher-priority-stream", 1)
        val plan = policy.planArtworkCache("a", 12, 0, budgetBytesOverride = 12)
        assertEquals(6, plan.targetEvictableBytes)
        assertEquals(18, policy.settings("a").cacheBudgetBytes)
        assertNotNull(engine.record(request("higher-priority-stream").identity))
        // The executor acknowledges artwork trimmed before committing the smaller cap.
        policy.planArtworkCache("a", 6, 0, budgetBytesOverride = 12)
        assertTrue(policy.setCacheBudgetBytes("a", 12).isEmpty())
        assertNotNull(engine.record(request("higher-priority-stream").identity))
        assertEquals(12, policy.stats("a").totalCacheBytes)
        // Once every evictable artwork byte is gone, stream LRU can enforce a still smaller cap.
        assertEquals(0, policy.planArtworkCache("a", 6, 0, budgetBytesOverride = 3).targetEvictableBytes)
        policy.planArtworkCache("a", 0, 0, budgetBytesOverride = 3)
        assertEquals(listOf("higher-priority-stream"), policy.setCacheBudgetBytes("a", 3).map { it.identity.rawId })
    }

    @Test fun clearCachePlanPreservesDownloadedAndPlayingArtworkAndOnlyClearsUnprotectedMedia() = fixtureDetailed { engine, policy, database ->
        val bound = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        bound.writeEntities(CacheWriteStamp(bound.issue(), 1, null), CacheEntitySource.Detail,
            CacheEntities(tracks = listOf(
                CacheTrackRecord("kept-download", null, "Downloaded", sourceContainer = AudioContainer.Mp3, artworkKey = "download-cover"),
                CacheTrackRecord("playing", null, "Current", sourceContainer = AudioContainer.Mp3, artworkKey = "playing-cover"),
                CacheTrackRecord("evictable", null, "Other", sourceContainer = AudioContainer.Mp3, artworkKey = "evictable-cover"))))
        val other = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("b", "http://127.0.0.2", "other"))
        other.writeEntities(CacheWriteStamp(other.issue(), 1, null), CacheEntitySource.Detail,
            CacheEntities(tracks = listOf(CacheTrackRecord("other-current", null, "Other account", artworkKey = "other-cover"))))
        val download = engine.enqueue(request("kept-download", AUDIO.size.toLong()))
        engine.writeCompletedTemporaryFile(download.downloadId, AUDIO)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(download.downloadId, metadata()))
        cache(policy, "playing", 1)
        cache(policy, "evictable", 2)
        policy.setProtectedIdentities(setOf(request("playing").identity, DownloadIdentity("b", "other-current", "original")))
        val oldBudget = policy.settings("a").cacheBudgetBytes
        val plan = policy.planClearCache("a", 30, 12)
        assertEquals(0, plan.targetEvictableBytes)
        assertEquals(setOf("download-cover", "playing-cover"), plan.protectedArtworkKeys.toSet())
        assertEquals(oldBudget, policy.settings("a").cacheBudgetBytes)
        // Clear can free the unprotected stream and the unpinned covers, not the playing one or its pinned cover.
        assertEquals(engine.records("a").first { it.identity.rawId == "evictable" }.fileSizeBytes + 30, policy.stats("a").clearableCacheBytes)
        policy.planClearCache("a", 0, 12)
        assertEquals(listOf("evictable"), policy.clearCache("a").map { it.identity.rawId })
        assertNotNull(engine.record(request("playing").identity))
        assertNotNull(engine.record(download.identity))
        assertEquals(12, policy.stats("a").artworkBytes)
        assertEquals(0, policy.stats("a").clearableCacheBytes, "after Clear there is nothing left it could free")
    }

    // A cover arriving plans its trim from inputs read off the main thread. Those plans must be the
    // policy's own: the same target and the same artwork kept, for every intent.
    @Test fun artworkInputsReadByThePlannerPlanExactlyAsThePolicyDoes() = fixtureDetailed { engine, policy, database ->
        val bound = SeenCacheStore(database, SeenCacheWallClock { 1L }).bind(CacheBinding("a", "http://127.0.0.1", "fixture"))
        bound.writeEntities(CacheWriteStamp(bound.issue(), 1, null), CacheEntitySource.Detail,
            CacheEntities(
                albums = listOf(CacheAlbumRecord("kept-album", "Kept", artworkKey = "album-cover")),
                tracks = listOf(
                    CacheTrackRecord("kept-download", "kept-album", "Downloaded", sourceContainer = AudioContainer.Mp3, artworkKey = "track-cover"),
                    CacheTrackRecord("playing", null, "Current", sourceContainer = AudioContainer.Mp3, artworkKey = "playing-cover"),
                    CacheTrackRecord("evictable", null, "Other", sourceContainer = AudioContainer.Mp3, artworkKey = "evictable-cover"))))
        val download = engine.enqueue(request("kept-download", AUDIO.size.toLong()))
        engine.writeCompletedTemporaryFile(download.downloadId, AUDIO)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(download.downloadId, metadata()))
        cache(policy, "playing", 1)
        cache(policy, "evictable", 2)
        val protected = setOf(request("playing").identity)
        policy.setProtectedIdentities(protected)
        policy.setCacheBudgetBytes("a", AUDIO.size.toLong() * 3 + 200)
        assertNotNull(policy.beginCacheWrite(request("in-flight", 40), 200), "an in-flight write counts against the budget")
        val epoch = assertNotNull(engine.heldMediaBinding("a")).epoch
        val planner = OfflineLibraryReconcilePlanner(database.database)
        val inputs = assertNotNull(planner.artworkCacheInputs("a", epoch, protected))
        assertNull(planner.artworkCacheInputs("a", "another-binding", protected), "another binding leaves the policy to plan")

        for ((reservation, override) in listOf(0L to null, 7L to null, 0L to 30L, 0L to 0L)) {
            val direct = policy.planArtworkCache("a", 25, 5, reservation, override)
            val fromInputs = policy.planArtworkCache("a", 25, 5, reservation, override, inputs)
            assertEquals(direct.targetEvictableBytes, fromInputs.targetEvictableBytes, "reservation $reservation override $override")
            assertEquals(direct.protectedArtworkKeys.toSet(), fromInputs.protectedArtworkKeys.toSet())
            assertEquals(setOf("playing-cover", "evictable-cover"), fromInputs.streamedArtworkKeys.toSet())
            assertEquals(direct.streamedArtworkKeys.toSet(), fromInputs.streamedArtworkKeys.toSet())
        }
        // A kept download keeps its own cover and its album's; playback keeps the playing one.
        assertEquals(setOf("track-cover", "album-cover", "playing-cover"), inputs.protectedArtworkKeys.toSet())
        assertTrue(policy.planArtworkCache("a", 25, 5).targetEvictableBytes > 0, "the comparison ran on a real target")
    }

    @Test fun releasingExplicitOwnershipKeepsAutomaticFileUntilLibraryMembershipIsRemoved() = fixture { engine, policy ->
        val requested = request("both", AUDIO.size.toLong())
        val row = engine.enqueue(requested)
        engine.writeCompletedTemporaryFile(row.downloadId, AUDIO)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId, metadata()))
        policy.reconcileAutomaticDownloads("a", listOf(AutomaticDownloadMember(requested, 1)))
        assertNull(engine.releaseExplicitDownload(requested.identity))
        assertNotNull(engine.record(requested.identity))
        assertTrue(engine.destinationExists(row.downloadId))
        assertEquals(0, engine.retention(requested.identity)?.explicit_download)
        policy.reconcileAutomaticDownloads("a", emptyList())
        assertNull(engine.record(requested.identity))
    }

    @Test fun changingPasswordKeepsARemovedSongUntilPlaybackReleasesIt() = fixtureDetailed { engine, policy, database ->
        val row = engine.enqueue(request("playing"))
        engine.writeCompletedTemporaryFile(row.downloadId, AUDIO)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId, metadata()))
        policy.setProtectedIdentities(setOf(row.identity))
        policy.releaseExplicitDownloads("a", listOf("playing"))

        val next = DownloadPolicyEngine(database.database, engine.files)
        val replacement = OfflineLibraryPolicy(database.database, next)
        next.reconcile(emptyList(), mapOf("a" to 2L), protectedPlayback = mapOf("a" to setOf("playing")))
        assertTrue(next.destinationExists(row.downloadId))
        replacement.setProtectedIdentities(setOf(row.identity))
        replacement.setProtectedIdentities(emptySet())
        assertNull(next.record(row.identity))
        assertFalse(engine.files.destinationExists(row))
    }

    @Test fun removalDuringPlaybackSurvivesRelaunchUnlessTheSongWasKeptAgain() = fixtureDetailed { engine, policy, database ->
        val rows = listOf("playing", "kept").map { id ->
            val row = engine.enqueue(request(id))
            engine.writeCompletedTemporaryFile(row.downloadId, AUDIO)
            assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId, metadata())).record
        }
        val kept = rows.last()
        FileSystem.SYSTEM.write(engine.files.mixPath(kept)) { write(AUDIO) }
        policy.setProtectedIdentities(rows.map { it.identity }.toSet())
        policy.releaseExplicitDownloads("a", listOf("playing", "kept"))
        policy.markCacheAccess(rows.first().identity, 2)
        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(policy.offlinePlaybackPlan("a", "playing", 2))
        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(engine.offlinePlaybackPlan(kept.identity))
        engine.prepareManualRetryIfNeeded(kept.identity, 2)
        assertEquals(kept.downloadId, engine.enqueue(request("kept")).downloadId)
        assertEquals(AUDIO.size.toLong(), engine.files.mixBytes(kept))
        assertIs<OfflinePlaybackPlanResult.Available>(policy.offlinePlaybackPlan("a", "kept", 2))
        assertEquals(setOf("kept"), OnDeviceMedia.trackSets(database.database, "a", null, null).local)
        assertEquals(setOf("kept"), OnDeviceMedia.localTracks(database.database, "a", null, null, setOf("playing", "kept")))
        cache(policy, "ordinary", 3)
        assertTrue(engine.destinationExists(rows.first().downloadId))

        val next = DownloadPolicyEngine(database.database, engine.files)
        next.reconcile(emptyList(), mapOf("a" to 1L))
        assertNull(next.record(rows.first().identity))
        assertFalse(engine.files.destinationExists(rows.first()))
        assertTrue(next.destinationExists(rows.last().downloadId))
        assertNotNull(next.record(request("ordinary").identity))
    }

    @Test fun releaseExplicitDownloadsRespectsAutomaticAndDefersProtectedPlayback() = fixture { engine, policy ->
        fun promoteTrack(id: String): DownloadRecord {
            val req = request(id, AUDIO.size.toLong())
            val row = engine.enqueue(req)
            engine.writeCompletedTemporaryFile(row.downloadId, AUDIO)
            return assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId, metadata())).record
        }
        val explicitOnly = promoteTrack("explicit-only")
        val bothOwned = promoteTrack("both-owned")
        val playing = promoteTrack("currently-playing")
        policy.reconcileAutomaticDownloads("a", listOf(AutomaticDownloadMember(request("both-owned", AUDIO.size.toLong()), 1)))
        policy.setProtectedIdentities(setOf(playing.identity))

        val outcome = policy.releaseExplicitDownloads("a", listOf("explicit-only", "both-owned", "currently-playing"))
        assertEquals(listOf("explicit-only"), outcome.removed.map { it.identity.rawId })
        assertEquals(setOf("both-owned"), outcome.retainedByAutomaticRawIds)
        assertEquals(setOf("currently-playing"), outcome.deferredProtectedRawIds)

        // Explicit-only was deleted immediately; automatic and protected files stay on disk for now.
        assertNull(engine.record(explicitOnly.identity))
        assertFalse(engine.destinationExists(explicitOnly.downloadId))
        assertNotNull(engine.record(bothOwned.identity))
        assertTrue(engine.destinationExists(bothOwned.downloadId))
        assertNotNull(engine.record(playing.identity))
        assertTrue(engine.destinationExists(playing.downloadId))

        // Once playback stops protecting the track, its deferred explicit removal finishes automatically.
        policy.setProtectedIdentities(emptySet())
        assertNull(engine.record(playing.identity))
        assertFalse(engine.destinationExists(playing.downloadId))
    }

    @Test fun qualityKeyedStreamCacheHitsOnCellularReplayAndNeverServesLowBitrateOnWifiOnline() = fixture { engine, policy ->
        val cellularRequest = DownloadRequest(
            DownloadIdentity("a", "cellular-song", streamCacheProfile(AudioContainer.Mp3, StreamingQuality.Kbps96)),
            AudioContainer.Mp3,
            PlaybackContentLength.Exact(AUDIO.size.toLong()),
            DownloadServerSnapshot(1000, AUDIO.size.toLong()),
            1,
            1,
        )
        val write = assertNotNull(policy.beginCacheWrite(cellularRequest, 200))
        assertTrue(policy.appendCacheWrite(write.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(write.writeId, metadata(), 2))

        // Replaying on cellular (96 kbps) hits the stream cache with no new network fetch.
        assertIs<OfflinePlaybackPlanResult.Available>(
            policy.offlinePlaybackPlan("a", "cellular-song", 3, StreamingQuality.Kbps96, allowLowerQualityFallback = false),
        )
        // Switching back to Wi-Fi (Original) while online does NOT serve the 96 kbps cellular transcode.
        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(
            policy.offlinePlaybackPlan("a", "cellular-song", 4, StreamingQuality.Original, allowLowerQualityFallback = false),
        )
        // Going offline falls back to the cached 96 kbps copy so it still plays.
        assertIs<OfflinePlaybackPlanResult.Available>(
            policy.offlinePlaybackPlan("a", "cellular-song", 5, StreamingQuality.Original, allowLowerQualityFallback = true),
        )

        // Conversely, caching Original satisfies a later cellular 96 kbps request with zero cellular data.
        val originalRequest = DownloadRequest(
            DownloadIdentity("a", "wifi-song", streamCacheProfile(AudioContainer.Mp3, StreamingQuality.Original)),
            AudioContainer.Mp3,
            PlaybackContentLength.Exact(AUDIO.size.toLong()),
            DownloadServerSnapshot(1000, AUDIO.size.toLong()),
            1,
            6,
        )
        val origWrite = assertNotNull(policy.beginCacheWrite(originalRequest, 200))
        assertTrue(policy.appendCacheWrite(origWrite.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(origWrite.writeId, metadata(), 7))
        assertIs<OfflinePlaybackPlanResult.Available>(
            policy.offlinePlaybackPlan("a", "wifi-song", 8, StreamingQuality.Kbps96, allowLowerQualityFallback = false),
        )
    }

    @Test fun legacyUntaggedStreamCachePlaysOnlyOfflineWhenUnknown() = fixture { engine, policy ->
        val legacy = DownloadRequest(
            DownloadIdentity("a", "legacy-song", "stream:Mp3"),
            AudioContainer.Mp3,
            PlaybackContentLength.Exact(AUDIO.size.toLong()),
            DownloadServerSnapshot(1000, AUDIO.size.toLong()),
            1,
            1,
        )
        val write = assertNotNull(policy.beginCacheWrite(legacy, 200))
        assertTrue(policy.appendCacheWrite(write.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(write.writeId, metadata(), 2))

        // With unknown legacy quality (Android), never substitute online; still play offline.
        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(
            policy.offlinePlaybackPlan("a", "legacy-song", 3, StreamingQuality.Original, allowLowerQualityFallback = false, legacyCacheQualityUnknown = true),
        )
        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(
            policy.offlinePlaybackPlan("a", "legacy-song", 4, StreamingQuality.Kbps96, allowLowerQualityFallback = false, legacyCacheQualityUnknown = true),
        )
        assertIs<OfflinePlaybackPlanResult.Available>(
            policy.offlinePlaybackPlan("a", "legacy-song", 5, StreamingQuality.Original, allowLowerQualityFallback = true, legacyCacheQualityUnknown = true),
        )
        // Default (Apple) preserves existing behaviour.
        assertIs<OfflinePlaybackPlanResult.Available>(
            policy.offlinePlaybackPlan("a", "legacy-song", 6, StreamingQuality.Original, allowLowerQualityFallback = false),
        )
    }

    @Test fun offlinePlaybackPlanRepairsVanishedRetainedDownloadAndReportsMissingFile() = fixture { engine, policy ->
        val req = request("gone-file", AUDIO.size.toLong())
        val row = engine.enqueue(req)
        engine.writeCompletedTemporaryFile(row.downloadId, AUDIO)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId, metadata()))
        val plan = assertIs<OfflinePlaybackPlanResult.Available>(engine.offlinePlaybackPlan(req.identity)).plan
        FileSystem.SYSTEM.delete(plan.absolutePath.toPath(), mustExist = true)

        assertIs<OfflinePlaybackPlanResult.MissingFile>(policy.offlinePlaybackPlan("a", "gone-file", 10))
        assertEquals(DownloadState.Interrupted, engine.record(row.downloadId)?.state)
    }

    @Test fun vanishedStreamCacheFileReturnsNotDownloadedNotMissingRetainedDownload() = fixture { engine, policy ->
        cache(policy, "cached-only", wall = 2)
        val cachedRow = assertNotNull(engine.record(DownloadIdentity("a", "cached-only", "original")))
        val plan = assertIs<OfflinePlaybackPlanResult.Available>(engine.offlinePlaybackPlan(cachedRow.identity)).plan
        FileSystem.SYSTEM.delete(plan.absolutePath.toPath(), mustExist = true)

        assertIs<OfflinePlaybackPlanResult.NotDownloaded>(policy.offlinePlaybackPlan("a", "cached-only", 10))
        assertNull(engine.record(cachedRow.downloadId))
    }

    @Test fun automaticDownloadsFollowOnlyAddedItemsAcrossShowsEverythingSwitches() = fixtureDetailed { engine, policy, db ->
        val database = db.database
        val cache = SeenCacheStore(db, SeenCacheWallClock { 100L }).bind(CacheBinding("a", "https://fixture.invalid", "alice"))
        val library = MyLibraryStore(database, cache)
        val planner = OfflineLibraryReconcilePlanner(database)
        // Two albums on the server: only album-added is in My Library; album-other is merely browsed/cached.
        val addedTrack = CacheTrackRecord(rawId = "track-added", title = "Added Song", albumRawId = "album-added", albumTitle = "Added Album", durationMilliseconds = 180_000L, sourceContainer = AudioContainer.Mp3)
        val otherTrack = CacheTrackRecord(rawId = "track-other", title = "Other Song", albumRawId = "album-other", albumTitle = "Other Album", durationMilliseconds = 180_000L, sourceContainer = AudioContainer.Mp3)
        val stamp = CacheWriteStamp(issueSeq = 1, fetchedAtWall = 100L, fetchedEpoch = null)
        cache.writeAlbumDetail(stamp, CacheAlbumRecord(rawId = "album-added", title = "Added Album", songCount = 1), listOf(addedTrack))
        cache.writeAlbumDetail(stamp, CacheAlbumRecord(rawId = "album-other", title = "Other Album", songCount = 1), listOf(otherTrack))
        library.setAdvertised(advertised = true, canChooseShows = true)
        library.applyFull(
            listed = mapOf(CacheItemKind.Album to listOf("album-added" to 1L)),
            firstIssueSeq = 1L,
            libraryClock = "2026-12-21T00:00:00.000Z",
            wall = 100L,
            showsEverything = false,
        )

        policy.setAutomaticDownloadsEnabled("a", true)
        val first = policy.reconcileFromSeenCache("a", credentialGeneration = 1, wallClockMilliseconds = 100L, allowNewDownloads = true)
        assertEquals(listOf("track-added"), first.queued.map { it.identity.rawId })
        assertTrue(first.removed.isEmpty())
        val row = assertNotNull(engine.record(DownloadIdentity("a", "track-added", DownloadIdentity.ORIGINAL_PROFILE)))
        engine.writeCompletedTemporaryFile(row.downloadId, AUDIO)
        assertIs<DownloadPromotionResult.Promoted>(engine.promote(row.downloadId, metadata()))

        // Switching to showsEverything = true must not fetch album-other, must not report reconcile work,
        // must not add album-other to hydration, and must keep track-added's download intact.
        library.setShowsEverything(true)
        val planAll = planner.plan("a", engine.heldMediaBinding("a")?.epoch, emptySet(), allowNewDownloads = true)
        assertFalse(planAll.needsReconcile)
        assertEquals(emptyList(), planAll.hydration?.albumIds)
        assertEquals(emptyList(), planAll.hydration?.trackIds)
        val whileAll = policy.reconcileFromSeenCache("a", credentialGeneration = 1, wallClockMilliseconds = 200L, allowNewDownloads = true)
        assertTrue(whileAll.queued.isEmpty())
        assertTrue(whileAll.removed.isEmpty())
        assertNull(engine.record(DownloadIdentity("a", "track-other", DownloadIdentity.ORIGINAL_PROFILE)))
        assertEquals(row.downloadId, engine.record(DownloadIdentity("a", "track-added", DownloadIdentity.ORIGINAL_PROFILE))?.downloadId)

        // Switching back to showsEverything = false must neither delete nor re-fetch track-added.
        library.setShowsEverything(false)
        val back = policy.reconcileFromSeenCache("a", credentialGeneration = 1, wallClockMilliseconds = 300L, allowNewDownloads = true)
        assertTrue(back.queued.isEmpty())
        assertTrue(back.removed.isEmpty())
        assertEquals(row.downloadId, engine.record(DownloadIdentity("a", "track-added", DownloadIdentity.ORIGINAL_PROFILE))?.downloadId)
        assertTrue(engine.destinationExists(row.downloadId))
    }

    private fun cache(policy: OfflineLibraryPolicy, id: String, wall: Long) {
        val write = assertNotNull(policy.beginCacheWrite(request(id, AUDIO.size.toLong()), 200))
        assertTrue(policy.appendCacheWrite(write.writeId, AUDIO, 0))
        assertIs<DownloadPromotionResult.Promoted>(policy.finishCacheWrite(write.writeId, metadata(), wall))
    }

    private fun fixture(block: (DownloadPolicyEngine, OfflineLibraryPolicy) -> Unit) = fixtureDetailed { engine, policy, _ -> block(engine, policy) }

    private fun fixtureDetailed(block: (DownloadPolicyEngine, OfflineLibraryPolicy, DulcetDatabaseStore) -> Unit) {
        val database = DulcetDatabaseStore.open(createTestDriver())
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "dulcet-offline-policy-${secureRandomBytes(8).toLowerHex()}"
        try {
            val engine = DownloadPolicyEngine(database.database, DownloadFileStore(root.toString(), FileSystem.SYSTEM))
            engine.reconcile(emptyList(), mapOf("a" to 1L))
            val policy = OfflineLibraryPolicy(database.database, engine)
            try { block(engine, policy, database) } finally { policy.close() }
        } finally {
            database.close()
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    private fun request(id: String, exact: Long? = null) = DownloadRequest(
        DownloadIdentity("a", id, "original"), AudioContainer.Mp3,
        exact?.let(PlaybackContentLength::Exact), DownloadServerSnapshot(1000, AUDIO.size.toLong()), 1, 1,
    )
    private fun metadata() = DownloadResponseMetadata("audio/mpeg", PlaybackContentLength.Exact(AUDIO.size.toLong()))
    private fun context() = DownloadSchedulingContext("a", 1, 1024, 100, ActiveTranscodeCounts(0, 0, 0))
    private companion object { val AUDIO = byteArrayOf(73, 68, 51, 4, 0, 0) }
}
