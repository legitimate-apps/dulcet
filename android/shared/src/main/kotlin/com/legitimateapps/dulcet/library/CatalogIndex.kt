package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.core.AndroidAlbumListType
import java.text.Normalizer
import java.util.Locale

/** Pure A–Z letter-index rules shared by phone lists and unit tests (same rules as DulcetCatalogIndex). */
public object CatalogIndex {
    public val LETTERS: List<String> = ('A'..'Z').map(Char::toString) + "#"
    private val ARTICLES = listOf("The ", "El ", "La ", "Los ", "Las ", "Le ", "Les ")

    /** The letter a name is filed under; "#" for anything outside A–Z. */
    public fun letter(name: String, skipsArticle: Boolean): String {
        var trimmed = name.trimStart()
        if (skipsArticle) {
            ARTICLES.firstOrNull { trimmed.length > it.length && trimmed.startsWith(it, ignoreCase = true) }
                ?.let { trimmed = trimmed.substring(it.length).trimStart() }
        }
        val first = trimmed.firstOrNull() ?: return "#"
        val folded = Normalizer.normalize(first.toString(), Normalizer.Form.NFKD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.uppercase(Locale.ROOT)
        return folded.firstOrNull()?.takeIf { it in 'A'..'Z' }?.toString() ?: "#"
    }

    public fun begins(letter: String, after: String?): Boolean =
        after == null || (after != letter && (letter == "#" || after == "#" || letter > after))

    public fun letterAt(y: Float, height: Float, letters: List<String> = LETTERS): String? =
        if (letters.isEmpty() || height <= 0f) null
        else letters[((y / height).coerceIn(0f, 0.9999f) * letters.size).toInt().coerceIn(0, letters.lastIndex)]

    /** Letters that fit without overlapping at the current height and text size, always keeping A and #. */
    public fun visibleLetters(availableHeightPx: Float, minLetterHeightPx: Float): List<String> {
        if (availableHeightPx <= 0f || minLetterHeightPx <= 0f) return emptyList()
        val maxCount = (availableHeightPx / minLetterHeightPx).toInt()
        if (maxCount < 3) return emptyList()
        if (maxCount >= LETTERS.size) return LETTERS
        return (0 until maxCount).map { LETTERS[(it * LETTERS.lastIndex) / (maxCount - 1)] }.distinct()
    }

    public fun isAvailableForSongs(sort: String): Boolean = sort.equals("title", ignoreCase = true)
    public fun isAvailableForArtists(sort: String): Boolean = sort.equals("title", ignoreCase = true)
    public fun isAvailableForAlbums(type: AndroidAlbumListType): Boolean =
        type == AndroidAlbumListType.AlphabeticalByName || type == AndroidAlbumListType.AlphabeticalByArtist

    /** First index in [names] at or past [targetLetter], respecting whether "#" leads or trails. */
    public fun indexForLetter(names: List<String>, targetLetter: String, skipsArticle: Boolean): Int? {
        if (names.isEmpty()) return null
        val nonLettersFirst = letter(names.first(), skipsArticle) == "#"
        fun rank(s: String) = if (s.length == 1 && s[0] in 'A'..'Z') (s[0] - 'A') + 1 else if (nonLettersFirst) 0 else 27
        val targetRank = rank(targetLetter)
        return names.indexOfFirst { rank(letter(it, skipsArticle)) >= targetRank }.takeIf { it >= 0 } ?: names.lastIndex
    }
}
