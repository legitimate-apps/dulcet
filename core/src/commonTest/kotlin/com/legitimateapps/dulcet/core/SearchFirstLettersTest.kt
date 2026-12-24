package com.legitimateapps.dulcet.core

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One or two letters read only the rows that lead; they must be the ones that lead the whole search. */
class SearchFirstLettersTest {
    private val syllables = listOf("ra", "re", "ro", "ri", "sa", "so", "mo", "lo", "the", "an")
    private val openings = listOf("", "", "", "", "(", "“", "¿", "'", "…")

    private fun withLibrary(test: (BoundSeenCache) -> Unit) {
        val store = DulcetDatabaseStore.open(createTestDriver())
        try {
            val cache = SeenCacheStore(store, SeenCacheWallClock { 1L }).bind(CacheBinding("account", "https://music.example", "listener"))
            val random = Random(5)
            fun name(words: Int) = openings.random(random) + (1..words).joinToString(" ") {
                (1..random.nextInt(1, 4)).joinToString("") { syllables.random(random) }.replaceFirstChar(Char::uppercase)
            }
            val artists = listOf("Ra", "U2", "R.A.", "MØ", "Radiohead") + List(900) { name(random.nextInt(1, 3)) }
            val albums = listOf("Ra", "“Ra”", "Re") + List(1_200) { name(random.nextInt(1, 3)) }
            fun credit(at: Int) = listOf(CacheCredit(CreditRole.Artist, artists[at % artists.size], "artist-${at % artists.size}"))
            cache.writeEntities(CacheWriteStamp(cache.issue(), 1, null), CacheEntitySource.Search, CacheEntities(
                artists = artists.mapIndexed { at, it -> 
                    CacheArtistRecord("artist-$at", it, albumCount = (at * 7) % 23, userState = CacheUserState(starred = at % 211 == 9))
                },
                albums = albums.mapIndexed { at, it -> CacheAlbumRecord("album-$at", it, credits = credit(at), year = 1970 + at % 50) },
                tracks = List(3_600) { at ->
                    CacheTrackRecord("song-$at", albumRawId = "album-${at / 3}", title = name(random.nextInt(1, 4)), albumTitle = albums[at / 3],
                        credits = credit(at / 3), discNumber = 1, trackNumber = at % 3 + 1, durationMilliseconds = 1_000L * at)
                },
            ))
            test(cache)
        } finally { store.close() }
    }

    private fun check(cache: BoundSeenCache, library: MyLibrarySearchable?): Int {
        var shorter = 0
        for (query in listOf("r", "s", "t", "u", "ra", "RA", "re", "ro", "th", "an", "u2", "mø", "x", "z", "(")) {
            val all = SeenCacheSearch(cache).search(query, library, everything = true).items
            val first = SeenCacheSearch(cache).search(query, library).items
            for (type in SearchResultType.entries) {
                val expected = all.filter { it.type == type }.map { it.id.rawId }
                val found = first.filter { it.type == type }.map { it.id.rawId }
                assertEquals(expected.take(found.size), found, "$query $type")
                if (found.size < expected.size) {
                    shorter += 1
                    assertTrue(found.size >= FIRST_ROWS, "$query $type stops at ${found.size} of ${expected.size}")
                }
            }
            fun leads(rows: List<SearchResultItem>) =
                topResultIndex(query, rows.map {
                    val artist = if (it.type == SearchResultType.Artist) cache.artist(it.id.rawId)?.record else null
                    LibrarySearchRow(it, SearchResultSource.Device, favourite = artist?.userState?.starred, rating = null, albumCount = artist?.albumCount)
                })?.let { rows[it].id.rawId }
            assertEquals(leads(all), leads(first), "what leads $query")
        }
        return shorter
    }

    @Test fun aFirstLetterBringsTheRowsThatLeadTheWholeSearch() = withLibrary { cache ->
        assertTrue(check(cache, null) >= 10, "the library must be large enough to be cut short")
    }

    @Test fun theFullerOfTwoArtistsComesFirst() = withLibrary { cache ->
        cache.writeEntities(CacheWriteStamp(cache.issue(), 2, null), CacheEntitySource.Search, CacheEntities(artists = listOf(
            CacheArtistRecord("one-song", "Raaa", albumCount = 1), CacheArtistRecord("well-known", "Rzz", albumCount = 40),
            CacheArtistRecord("favourite", "Rzzz", albumCount = 2, userState = CacheUserState(starred = true)))))
        fun rows(query: String) = SeenCacheSearch(cache).search(query).items.filter { it.type == SearchResultType.Artist }
        fun artists(query: String) = rows(query).map { it.id.rawId }
        assertTrue(artists("r").indexOf("favourite") < artists("r").indexOf("well-known"))
        assertEquals("well-known", artists("r").first { !it.startsWith("artist-") && it != "favourite" })
        assertEquals("ra", rows("ra").first().title.filter(Char::isLetter).lowercase(), "a name that is exactly the text stays first")
        assertEquals(listOf("well-known", "favourite"), artists("rzz"))
    }

    @Test fun soDoesAFirstLetterInMyLibrary() = withLibrary { cache ->
        val some = (0 until 3_600).filter { it % 4 != 0 }
        val library = MyLibrarySearchable((0 until 905).map { "artist-$it" }.toSet(), (0 until 1_203 step 2).map { "album-$it" }.toSet(),
            some.map { "song-$it" }.toSet(), setOf("album-4", "album-8"))
        assertTrue(check(cache, library) >= 5, "My Library must be large enough to be cut short")
    }
}
