package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.core.AndroidAlbumListType
import com.legitimateapps.dulcet.core.AndroidLibrarySearchRow
import com.legitimateapps.dulcet.core.AndroidLibrarySearchRowSource
import com.legitimateapps.dulcet.core.ProviderItemId
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.search.SearchWords
import com.legitimateapps.dulcet.search.lyricLineMatchRanges
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CatalogIndexTest {
    @Test
    fun letterRulesHandleArticlesAccentsDigitsAndCyrillic() {
        val artists = listOf(
            "Édith Piaf", "The Eagles", "El Paso", "La Femme", "Los Planetas", "Las Ketchup",
            "Le Tigre", "les Rita Mitsouko", "Lé", "The", "Über", "Zed", "2Pac", "Кино",
        )
        assertEquals(
            listOf("E", "E", "P", "F", "P", "K", "T", "R", "L", "T", "U", "Z", "#", "#"),
            artists.map { CatalogIndex.letter(it, skipsArticle = true) },
        )
        assertEquals("T", CatalogIndex.letter("The End", skipsArticle = false))
        assertEquals("#", CatalogIndex.letter("1989", skipsArticle = false))
        assertEquals("#", CatalogIndex.letter("Кино", skipsArticle = false))
        val marked = listOf(
            "“Heroes”", "’Til I Can Make It on My Own", "¿Cómo así?", "(Sittin’ On) The Dock of the Bay",
            "…Baby One More Time", "\u2060Alpha", "#1 Hit", "\$ome \$exy", "★★★", "&",
        )
        assertEquals(
            listOf("H", "T", "C", "S", "B", "A", "#", "#", "#", "#"),
            marked.map { CatalogIndex.letter(it, skipsArticle = false) },
        )
        assertEquals("H", CatalogIndex.letter("The “Heroes”", skipsArticle = true))
        assertEquals("T", CatalogIndex.letter("“The Heroes”", skipsArticle = true))

        assertEquals(
            listOf("A", "H", "H", "I", "I", "#"),
            CatalogIndex.rowLetters(listOf("Alpha", "“Heroes”", "Home", "Indigo", "“Intro”", "100 gecs"), skipsArticle = false),
        )
        val alone = listOf("Indigo", "“Jazz”", "Kite", "’Zoo", "100 gecs")
        assertEquals(listOf("I", "J", "K", "Z", "#"), CatalogIndex.rowLetters(alone, skipsArticle = false))
        assertEquals(listOf("#", "Z", "K", "J", "I"), CatalogIndex.rowLetters(alone.reversed(), skipsArticle = false))
        val marksFirst = listOf("(Sittin’ On)", "“Heroes”", "“Alpha”", "#1 Hit", "Alpha", "Beta")
        assertEquals(listOf("#", "#", "#", "#", "A", "B"), CatalogIndex.rowLetters(marksFirst, skipsArticle = false))
        assertEquals(4, CatalogIndex.indexForLetter(marksFirst, "A", skipsArticle = false))
        assertEquals(0, CatalogIndex.indexForLetter(marksFirst, "#", skipsArticle = false))
    }

    @Test
    fun sortOrdersAndPositionMappingMatchCatalogIndexRules() {
        assertTrue(CatalogIndex.isAvailableForSongs("title"))
        assertFalse(CatalogIndex.isAvailableForSongs("artist"))
        assertFalse(CatalogIndex.isAvailableForSongs("server"))
        assertTrue(CatalogIndex.isAvailableForArtists("title"))
        assertFalse(CatalogIndex.isAvailableForArtists("titleDescending"))
        assertTrue(CatalogIndex.isAvailableForAlbums(AndroidAlbumListType.AlphabeticalByName))
        assertTrue(CatalogIndex.isAvailableForAlbums(AndroidAlbumListType.AlphabeticalByArtist))
        assertFalse(CatalogIndex.isAvailableForAlbums(AndroidAlbumListType.Newest))

        assertEquals("A", CatalogIndex.letterAt(-10f, 270f))
        assertEquals("M", CatalogIndex.letterAt(125f, 270f))
        assertEquals("#", CatalogIndex.letterAt(269.9f, 270f))

        val thinned = CatalogIndex.visibleLetters(availableHeightPx = 300f, minLetterHeightPx = 30f)
        assertEquals(10, thinned.size)
        assertEquals("A", thinned.first())
        assertEquals("#", thinned.last())

        val names = listOf("Alpha", "The Beta", "Éclair", "2Pac")
        assertEquals(1, CatalogIndex.indexForLetter(names, "B", skipsArticle = true))
        assertEquals(2, CatalogIndex.indexForLetter(names, "E", skipsArticle = true))
        assertEquals(3, CatalogIndex.indexForLetter(names, "#", skipsArticle = true))
    }

    @Test
    fun lyricMatchWordsAreNotTreatedAsTyposAndHighlightWholeWords() {
        val song = SearchResultItem(
            id = ProviderItemId("p", "t1"), type = SearchResultType.Track, title = "Sundial",
            credits = emptyList(), albumTitle = null, year = null, duration = null,
            discNumber = null, trackNumber = null, sourceContainer = null, mediaSourceId = null, artworkKey = null,
        )
        val lyricRow = AndroidLibrarySearchRow(
            item = song, source = AndroidLibrarySearchRowSource.Server,
            favourite = null, rating = null, playability = null,
            lyricLine = "Three café shadows count", lyricOnly = true,
        )
        assertTrue(SearchWords.offered("three cafe shadows", listOf(lyricRow)).isEmpty())
        val ranges = lyricLineMatchRanges("Three café shadows count", "cafe shadows")
        assertEquals(listOf("café", "shadows"), ranges.map { "Three café shadows count".substring(it) })
    }
}
