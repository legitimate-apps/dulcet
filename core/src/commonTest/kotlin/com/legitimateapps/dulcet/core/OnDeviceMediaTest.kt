package com.legitimateapps.dulcet.core

import okio.FileSystem
import okio.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The one "on the phone" rule (§14.5.1, §28 2026-12-09), on the shape of an album found on a
 * phone: one explicit download, two automatic ones, two streamed copies the cache kept (each with
 * a retention row owning nothing), one stream still being written, and songs never fetched.
 */
class OnDeviceMediaTest {
    @Test
    fun streamedCopiesPlayHereButAreNeverDownloaded() = withAlbumOnPhone { database, root ->
        val sets = OnDeviceMedia.trackSets(database.database, SERVER, FileSystem.SYSTEM, root)
        assertEquals(setOf("gold", "silence", "unity"), sets.downloaded)
        assertEquals(setOf("gold", "silence", "unity", "elevate", "truck"), sets.local)
        // The reader's source is the same rule, not a second copy of it.
        val reader = DownloadedTrackSource.fromDownloads(database.database, root.toString(), FileSystem.SYSTEM)
        assertEquals(sets, reader.trackSets(SERVER))
    }

    /** Automatic downloads are asked for the newest addition first, so their batch arrives the wrong way round. */
    @Test
    fun theLatestDownloadComesFirstWhetherItWasAskedForOrAutomatic() {
        fun picked(id: String) = OnDeviceMedia.KeptDownload(id, null)
        fun automatic(id: String, added: Long) = OnDeviceMedia.KeptDownload(id, added)
        val asked = listOf(
            picked("oldest"), automatic("added-3", 3), automatic("added-1", 1), automatic("added-7", 7),
            automatic("added-5", 5), picked("tapped"), automatic("old-addition", 2), picked("oldest"),
        )
        assertEquals(
            listOf("oldest", "old-addition", "tapped", "added-7", "added-5", "added-3", "added-1"),
            OnDeviceMedia.newestFirst(asked),
        )
        assertEquals(emptyList(), OnDeviceMedia.newestFirst(emptyList()))
    }

    @Test
    fun theOrderNamesExactlyTheDownloadedSongs() = withAlbumOnPhone { database, root ->
        val sets = OnDeviceMedia.trackSets(database.database, SERVER, FileSystem.SYSTEM, root)
        assertEquals(sets.downloaded, sets.newestFirst.toSet())
        assertEquals(sets.downloaded.size, sets.newestFirst.size)
    }

    @Test
    fun aDownloadedAlbumListsOnlyItsDownloadedSongsAndCountsThem() {
        val album = LibraryItem.Album(
            "crooked", "Crooked Rain", null, null, 1994, null, 12 * 1_000L, 12, null, null, null, null, true,
        )
        val tracks = listOf("silence", "elevate", "stop", "gold", "unity", "truck").mapIndexed { index, id ->
            LibraryItem.Track(
                rawId = id, title = id, albumRawId = "crooked", albumTitle = "Crooked Rain", artistName = null,
                artistRawId = null, discNumber = 1, trackNumber = index + 1, durationMilliseconds = 1_000L,
                sourceContainer = null, artworkKey = null, starred = null, userRating = null, playCount = null,
                playability = if (id == "stop") LibraryPlayability.Streamable else LibraryPlayability.Downloaded,
                metadataMissing = false,
            )
        }
        val full = LibraryPublication(
            LibraryQuery.Album("crooked", downloadedOnly = true), 0, LibraryFreshness.Loading, LibraryCoverage.UnverifiedScanning, 12, album, tracks,
            LibraryItemsState.Present, LibraryItemsOrder.Server,
        )
        val shown = full.onlyDownloaded(setOf("gold", "silence", "unity"))
        assertEquals(listOf("silence", "gold", "unity"), shown.items.map { it.rawId })
        assertEquals(12, (shown.header as LibraryItem.Album).songCount)
        assertEquals(LibraryCoverage.Complete, shown.coverage)
        assertEquals(3_000L, (shown.header as LibraryItem.Album).durationMilliseconds)
        assertEquals(3, shown.total)
    }

    @Test
    fun theQueueAsksMemoryNotTheDatabaseUntilMediaChanges() = withAlbumOnPhone { database, root ->
        val index = OnDeviceMediaIndex(database.database, root.toString(), FileSystem.SYSTEM)
        assertTrue(index.isPlayableHere(SERVER, "elevate"))
        assertTrue(index.isPlayableHere(SERVER, "gold"))
        assertFalse(index.isPlayableHere(SERVER, "stop"))
        assertFalse(index.isPlayableHere(SERVER, "writing"))
        // The file goes behind the index's back: it answers from memory until told.
        FileSystem.SYSTEM.delete(root / "gold.bin")
        assertTrue(index.isPlayableHere(SERVER, "gold"))
        index.invalidate()
        assertFalse(index.isPlayableHere(SERVER, "gold"))
        assertFalse(index.isPlayableHere("server:other", "elevate"))
    }

    private fun withAlbumOnPhone(block: (DulcetDatabaseStore, Path) -> Unit) {
        val database = DulcetDatabaseStore.open(createTestDriver())
        val root = FileSystem.SYSTEM_TEMPORARY_DIRECTORY / "dulcet-on-device-${secureRandomBytes(8).toLowerHex()}"
        FileSystem.SYSTEM.createDirectories(root)
        try {
            val downloads = database.database.downloadsQueries
            val retention = database.database.offlineLibraryQueries
            fun row(rawId: String, profile: String, state: String, explicit: Long?, automatic: Long?) {
                val file = "$rawId.bin"
                downloads.insertDownload(SERVER, rawId, profile, "download-$rawId", file, 4L)
                downloads.insertDownloadPolicyState(SERVER, rawId, profile, "mp3", null, null, 0, 0, NOW)
                downloads.updateDownloadState(state, "download-$rawId")
                FileSystem.SYSTEM.write(root / file) { write(byteArrayOf(1, 2, 3, 4)) }
                if (explicit != null && automatic != null) {
                    retention.upsertRetention(SERVER, rawId, profile, explicit, automatic, 0, NOW)
                }
            }
            row("gold", "original", "complete", 1, 1)
            row("silence", "original", "complete", 0, 1)
            row("unity", "original", "stale", 0, 1)
            row("elevate", "stream:Flac:original", "complete", 0, 0)
            row("truck", "stream:Flac:original", "complete", 0, 0)
            row("writing", "stream:Flac:original", "downloading", 0, 0)
            block(database, root)
        } finally {
            database.close()
            FileSystem.SYSTEM.deleteRecursively(root, mustExist = false)
        }
    }

    private companion object {
        const val SERVER = "server:opaque"
        const val NOW = 1_800_000_000_000L
    }
}
