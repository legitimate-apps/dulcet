package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.core.AndroidAlbumListType
import java.text.Normalizer
import java.util.Locale

/** Pure A–Z letter-index rules shared by phone lists and unit tests (same rules as DulcetCatalogIndex). */
public object CatalogIndex {
    public val LETTERS: List<String> = ('A'..'Z').map(Char::toString) + "#"
    private val ARTICLES = listOf("The ", "El ", "La ", "Los ", "Las ", "Le ", "Les ")

    private fun isLeadingMark(cp: Int): Boolean = Character.isWhitespace(cp) || when (Character.getType(cp)) {
        Character.CONNECTOR_PUNCTUATION.toInt(),
        Character.DASH_PUNCTUATION.toInt(),
        Character.START_PUNCTUATION.toInt(),
        Character.END_PUNCTUATION.toInt(),
        Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
        Character.FINAL_QUOTE_PUNCTUATION.toInt(),
        Character.OTHER_PUNCTUATION.toInt(),
        Character.FORMAT.toInt(),
        Character.CONTROL.toInt(),
        Character.SPACE_SEPARATOR.toInt(),
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt() -> true
        else -> false
    }

    /** Leaves out leading punctuation, format, control and space characters when a letter or digit follows. */
    public fun stripLeadingMarks(value: String): String {
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            if (!isLeadingMark(cp)) break
            i += Character.charCount(cp)
        }
        if (i == 0 || i >= value.length) return value
        return if (Character.isLetterOrDigit(value.codePointAt(i))) value.substring(i) else value
    }

    private fun trimForIndex(name: String, skipsArticle: Boolean): String {
        var trimmed = name.trimStart()
        if (skipsArticle) {
            ARTICLES.firstOrNull { trimmed.length > it.length && trimmed.startsWith(it, ignoreCase = true) }
                ?.let { trimmed = trimmed.substring(it.length).trimStart() }
        }
        return trimmed
    }

    private fun asciiLetter(value: String): String {
        if (value.isEmpty()) return "#"
        val first = String(Character.toChars(value.codePointAt(0)))
        val folded = Normalizer.normalize(first, Normalizer.Form.NFKD)
            .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.uppercase(Locale.ROOT)
        return folded.firstOrNull()?.takeIf { it in 'A'..'Z' }?.toString() ?: "#"
    }

    /** The letter a name is filed under; "#" for anything outside A–Z. */
    public fun letter(name: String, skipsArticle: Boolean): String =
        asciiLetter(stripLeadingMarks(trimForIndex(name, skipsArticle)))

    /**
     * The heading letter of each row in the order it stands in. A row behind a mark keeps its letter where that fits
     * between its neighbours; a server that sorts the marks elsewhere has it under "#".
     */
    public fun rowLetters(names: List<String>, skipsArticle: Boolean): List<String> {
        val marked = BooleanArray(names.size)
        val letters = names.mapIndexedTo(ArrayList(names.size)) { index, name ->
            val trimmed = trimForIndex(name, skipsArticle)
            val bare = stripLeadingMarks(trimmed)
            asciiLetter(bare).also { marked[index] = it != "#" && bare.length != trimmed.length }
        }
        if (marked.none { it }) return letters
        val plain = letters.filterIndexed { index, letter -> !marked[index] && letter != "#" }
        val falls = plain.isNotEmpty() && plain.first() > plain.last()
        val following = arrayOfNulls<String>(letters.size)
        for (index in letters.lastIndex - 1 downTo 0) following[index] = if (marked[index + 1]) following[index + 1] else letters[index + 1]
        var previous: String? = null
        for (index in letters.indices) {
            val letter = letters[index]
            if (marked[index] && letter != previous) {
                val before = previous.takeIf { it != "#" }
                val after = following[index].takeIf { it != "#" }
                val (low, high) = if (falls) after to before else before to after
                if (before == null && after == null || letter < (low ?: letter) || letter > (high ?: letter)) letters[index] = "#"
            }
            previous = letters[index]
        }
        return letters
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
        val letters = rowLetters(names, skipsArticle)
        val nonLettersFirst = letters.first() == "#"
        fun rank(s: String) = if (s.length == 1 && s[0] in 'A'..'Z') (s[0] - 'A') + 1 else if (nonLettersFirst) 0 else 27
        val targetRank = rank(targetLetter)
        return letters.indexOfFirst { rank(it) >= targetRank }.takeIf { it >= 0 } ?: names.lastIndex
    }
}
