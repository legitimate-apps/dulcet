package com.legitimateapps.dulcet.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class AppleAtmosSongTest {
    private fun browseTrack(mark: Boolean) =
        Json.parseToJsonElement(atmosSong(mark.toString())).jsonObject.libraryTrack("server")

    private fun withCachedSong(check: (Boolean, BoundSeenCache, CachedTrack) -> Unit) {
        for (mark in listOf(true, false)) withSeenCache { store, _ ->
            val cache = store.bind(CacheBinding("server", "https://music.example", "listener"))
            val record = CacheTrackRecord("song", "album", "Atlas", atmos = mark)
            assertEquals(setOf("song"), cache.rememberUnseenTracks(listOf(record)))
            check(mark, cache, assertNotNull(cache.track("song")))
        }
    }

    @Test fun browseAndAutoplayCandidatesExportAtmos() {
        for (mark in listOf(true, false)) {
            assertEquals(mark, browseTrack(mark).toAppleDto().atmos)
        }
    }

    @Test fun readerItemExportsCachedAtmos() = withCachedSong { mark, _, cached ->
        val item = cached.toItem(null, LibraryPlayability.Downloaded)
        assertEquals(mark, item.toApple("server").atmos)
    }

    @Test fun readerSearchRowExportsCachedAtmos() = withCachedSong { mark, cache, _ ->
        val result = SeenCacheSearch(cache).search("atlas").items.single()
        val row = LibrarySearchRow(result, SearchResultSource.Device, null, null)
        assertEquals(mark, row.toApple().atmos)
    }

    @Test fun searchResultDtoExportsAtmos() = withCachedSong { mark, cache, _ ->
        val result = SeenCacheSearch(cache).search("atlas").items.single()
        val page = SearchPage(listOf(result), 0, 0, 1, 0, 0, 1, false, false, false)
        val outcome = SearchPageResult.Loaded(page).toAppleOutcome()
        assertEquals(mark, assertNotNull(outcome.page).results.single().atmos)
    }

    @Test fun myLibrarySongExportsCachedAtmos() = withCachedSong { mark, _, cached ->
        val snapshot = MyLibrarySnapshot(
            availability = MyLibraryAvailability.Available, syncState = MyLibrarySyncState.Current,
            lastError = null, lastReadAtWall = 10L, albums = emptyList(), artists = emptyList(),
            songs = listOf(MyLibrarySong(assertNotNull(cached.record), pending = false, rank = 1L)),
            memberIds = mapOf(CacheItemKind.Track to setOf("song")), albumsWithMemberSongs = emptySet(),
            complete = true,
            showsEverything = mark,
            canChooseShows = true,
        )
        val publication = snapshot.toApple(sequence = 1)
        assertEquals(mark, publication.songs.single().atmos)
        assertEquals(mark, publication.showsEverything)
        assertEquals(true, publication.canChooseShows)
    }

    @Test fun autoplayTrackPublishesItsAtmosFlag() {
        for (mark in listOf(true, false)) assertEquals(mark, autoplay(mark).atmos)
    }

    @Test fun autoplayTrackReturnsAtmosToTheQueueCache() {
        for (mark in listOf(true, false)) {
            assertEquals(mark, autoplay(mark).toCacheRecord().atmos)
        }
    }

    private fun autoplay(mark: Boolean) = ApplePlaybackAutoplayTrackDto(
        rawId = "song", title = "Atlas", credits = emptyList(), albumTitle = null, albumRawId = "album",
        discNumber = 1, trackNumber = 1, durationMilliseconds = 60000, sourceContainer = "Flac",
        artworkKey = null, atmos = mark,
    )
}
