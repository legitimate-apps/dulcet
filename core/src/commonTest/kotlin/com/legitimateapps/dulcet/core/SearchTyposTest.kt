package com.legitimateapps.dulcet.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Typing mistakes and the order of an artist's songs, over the production device search. */
class SearchTyposTest {
    private fun withCache(test: (BoundSeenCache) -> Unit) {
        val store = DulcetDatabaseStore.open(createTestDriver())
        try {
            test(SeenCacheStore(store, SeenCacheWallClock { 1L }).bind(CacheBinding("account", "https://music.example", "listener")))
        } finally { store.close() }
    }

    private fun BoundSeenCache.write(artists: List<CacheArtistRecord> = emptyList(), albums: List<CacheAlbumRecord> = emptyList(), tracks: List<CacheTrackRecord> = emptyList()) {
        writeEntities(CacheWriteStamp(issue(), 1, null), CacheEntitySource.Search, CacheEntities(artists = artists, albums = albums, tracks = tracks))
    }

    private fun BoundSeenCache.artistsOfTheTable() = write(SearchTypoCases.artists.map { CacheArtistRecord("artist:$it", it) })

    private fun BoundSeenCache.titles(query: String) = SeenCacheSearch(this).search(query).items.map { it.title }

    private fun song(id: String, title: String, album: String = "Album", artist: String = "Radiohead", disc: Int = 1, track: Int = 1, plays: Long? = null) =
        CacheTrackRecord(id, albumRawId = "album:$album", title = title, albumTitle = album, credits = listOf(CacheCredit(CreditRole.Artist, artist, "artist:$artist")),
            discNumber = disc, trackNumber = track, durationMilliseconds = 1_000L * id.hashCode().mod(100_000), userState = CacheUserState(playCount = plays))

    @Test fun aMistypedNameFindsAndLeadsWithTheArtist() = withCache { cache ->
        cache.artistsOfTheTable()
        val wrong = SearchTypoCases.finds.mapNotNull { (typed, artist) ->
            val rows = SeenCacheSearch(cache).search(typed).items.map { LibrarySearchRow(it, SearchResultSource.Device, null, null) }
            val lead = topResultIndex(typed, rows)?.let { rows[it].item.title }
            if (lead == artist && rows.first().item.title == artist) null else "$typed: lead $lead, rows ${rows.map { it.item.title }}"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test fun shortAndDistantWordsFindNothing() = withCache { cache ->
        cache.artistsOfTheTable()
        assertEquals(emptyList(), SearchTypoCases.findsNothing.filter { cache.titles(it).isNotEmpty() }.map { it to cache.titles(it) })
    }

    @Test fun aNameTypedRightLeadsAndGuessesOnlyFollowIt() = withCache { cache ->
        cache.artistsOfTheTable()
        SearchTypoCases.exact.forEach { (typed, artists) -> assertEquals(artists, cache.titles(typed), typed) }
        cache.write(listOf(CacheArtistRecord("a1", "Queens"), CacheArtistRecord("a2", "Queeen")))
        assertEquals(listOf("Queen", "Queens", "Queeen"), cache.titles("queen"), "a guess fills in after two real matches")
        cache.write(listOf(CacheArtistRecord("a3", "Queensrÿche")))
        assertEquals(listOf("Queen", "Queens", "Queensrÿche"), cache.titles("queen"), "three real matches need no guess")
    }

    @Test fun mistakesAreCountedAsALetterOrASwap() {
        assertEquals(1, SearchTypos.mistakes("radiohaed", "radiohead", 2))
        assertEquals(2, SearchTypos.mistakes("rdaiohaed", "radiohead", 2))
        assertEquals(null, SearchTypos.mistakes("rdaiohaed", "radiohead", 1))
        assertEquals(1, SearchTypos.mistakes("radioha", "radiohead", 1, asPrefix = true))
        assertNull(SearchTypos.mistakes("ab", "abcd", 1))
        assertEquals(listOf(0, 1, 1, 2, 0), listOf("sia", "abba", "beatles", "coldplay", "1989").map(SearchTypos::allowed))
    }

    @Test fun wordsSpreadOverSongAndArtistFindTheSongMistypedOrNot() = withCache { cache ->
        cache.write(tracks = listOf(song("creep", "Creep"), song("other", "Creep", artist = "Someone"), song("lucky", "Lucky")))
        assertEquals(listOf("creep"), SeenCacheSearch(cache).search("radiohead creep").items.map { it.id.rawId })
        assertEquals(listOf("creep"), SeenCacheSearch(cache).search("radiohaed crep").items.map { it.id.rawId })
    }

    @Test fun namesWrittenAfterTheFirstMistypedSearchAreKnownToo() = withCache { cache ->
        cache.artistsOfTheTable()
        assertEquals(emptyList(), cache.titles("portishaed"))
        cache.write(listOf(CacheArtistRecord("new", "Portishead")))
        assertEquals(listOf("Portishead"), cache.titles("portishaed"))
        cache.write(listOf(CacheArtistRecord("new", "Massive Attack")))
        assertEquals(listOf("Massive Attack"), cache.titles("masive attack"), "a renamed row")
        assertEquals(emptyList(), cache.titles("portishaed"), "its old name")
    }

    @Test fun anArtistsSongsGoByListensThenOwnPlaysThenAlbumOrder() = withCache { cache ->
        cache.write(
            listOf(CacheArtistRecord("artist:Radiohead", "Radiohead")),
            listOf("Old" to 1993, "New" to 2007).map { (name, year) ->
                CacheAlbumRecord("album:$name", name, credits = listOf(CacheCredit(CreditRole.AlbumArtist, "Radiohead", "artist:Radiohead")), year = year)
            },
            listOf(
                song("t1", "Airbag", "Old", track = 2), song("t2", "Bones", "Old", track = 1), song("t3", "Codex", "New", disc = 2),
                song("t4", "Videotape", "New", track = 9), song("t5", "Played", "Old", track = 7, plays = 4),
                song("t6", "Creep", "Old", track = 8), song("t7", "Karma Police", "New", track = 8, plays = 90),
            ),
        )
        cache.rememberListens(mapOf("t6" to 900L, "t7" to 500L), 1)
        fun songs(query: String) = SeenCacheSearch(cache).search(query).items.filter { it.type == SearchResultType.Track }.map { it.title }
        val order = listOf("Creep", "Karma Police", "Played", "Videotape", "Codex", "Bones", "Airbag")
        assertEquals(order, songs("radiohead"))
        assertEquals(order, songs("radiohaed"), "and under a mistyped name")
    }

    @Test fun listensSurviveARelaunch() {
        val store = DulcetDatabaseStore.open(createTestDriver())
        try {
            fun bind() = SeenCacheStore(store, SeenCacheWallClock { 1L }).bind(CacheBinding("account", "https://music.example", "listener"))
            bind().rememberListens(mapOf("t" to 7L), 1)
            assertEquals(7L, bind().listens("t"))
            assertNull(bind().listens("u"))
        } finally { store.close() }
    }

    @Test fun rankingNeverDependsOnTheOrderRowsArriveIn() {
        val rows = (0 until 30).map { i ->
            SearchResultItem(ProviderItemId("p", "id-$i"), if (i % 10 == 0) SearchResultType.Album else SearchResultType.Track, "Song ${i % 7}",
                listOf(Credit(CreditRole.Artist, if (i % 3 == 0) "Radiohead" else "Radiohaed", null)), "Album ${i % 4}", if (i % 10 == 0) 1990 + i else null,
                null, 1, i % 5, null, null, null, albumRawId = "id-${i % 4 * 10}")
        }
        val standing = { id: String -> SongStanding(id.last().digitToInt().takeIf { it > 6 }?.toLong(), id.length.toLong()) }
        val once = rankResultsStably("radiohead", rows, standing = standing)
        repeat(20) { assertEquals(once, rankResultsStably("radiohead", rows.shuffled(kotlin.random.Random(it)), standing = standing)) }
        assertTrue(once.isNotEmpty())
    }
}
