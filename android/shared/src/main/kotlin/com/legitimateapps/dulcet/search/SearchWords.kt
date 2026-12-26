package com.legitimateapps.dulcet.search

import com.legitimateapps.dulcet.core.AndroidLibrarySearchRow
import com.legitimateapps.dulcet.core.SearchResultType
import java.text.Normalizer
import java.util.Locale

/** [text] is what the typed words could become; [typed] is the part that is typed already, null where they were a slip. */
public data class SearchWord(val text: String, val typed: IntRange?)

/**
 * What the typed words could become, from what they found: "rad" offers "radiohead". Read from the results on the
 * page, so it asks nobody and offers nothing that finds nothing. The same rules as on Apple's side.
 */
public object SearchWords {
    private const val SHOWN = 3
    private const val CONSIDERED = 40
    private val spaces = Regex("\\s+")

    public fun offered(query: String, rows: List<AndroidLibrarySearchRow>): List<SearchWord> {
        val typed = query.trim().replace(spaces, " ").lowercase(Locale.ROOT)
        val considered = rows.take(CONSIDERED)
        val results = considered.map { it.item }
        if (typed.isEmpty() || results.isEmpty()) return emptyList()
        val key = Folded(typed).text
        val words = mutableListOf<SearchWord>()
        val seen = mutableSetOf<String>()
        fun offer(text: String, evenWithout: Boolean = false) {
            val folded = Folded(text)
            val place = folded.place(key)
            if (words.size < SHOWN && text.isNotEmpty() && (place != null || evenWithout) && seen.add(folded.text)) words += SearchWord(text, place)
        }
        val names = results.flatMap { result -> listOf(result.title) + result.credits.map { it.name } }.map(::plain)
        // A name typed to its end comes first, then what begins with the typed words, then what has them further on.
        names.filter { Folded(it).text == key }.forEach { offer(it) }
        names.filter { Folded(it).text.startsWith(key) }.forEach { offer(it) }
        // An artist's name leads on to their music.
        results.filter { it.type != SearchResultType.Artist }.forEach { result ->
            result.credits.map { plain(it.name) + " " + plain(result.title) }.filter { Folded(it).text.startsWith(key) }.forEach { offer(it) }
        }
        names.forEach { offer(it) }
        // Nothing found has the words in it: they were a slip of the finger, unless a line of the lyrics has them.
        val firstRow = considered.first()
        val first = firstRow.item
        val all = Folded((listOf(first.title, first.albumTitle.orEmpty()) + first.credits.map { it.name }).joinToString(" ")).text
        if (words.isEmpty() && firstRow.lyricLine == null && !key.split(' ').all { it in all }) offer(plain(first.title), evenWithout = true)
        return words
    }

    /** A name as somebody would type it: small, and without "(Remastered 2009)". */
    private fun plain(name: String): String {
        val note = name.indexOfAny(charArrayOf('(', '['), startIndex = 1)
        return (if (note > 0) name.take(note) else name).trim().lowercase(Locale.ROOT)
    }

    /** A text without accents, that still knows where each of its letters came from. */
    private class Folded(source: String) {
        private val origins = mutableListOf<Int>()
        private val original = source
        val text: String = buildString {
            source.forEachIndexed { index, letter ->
                Normalizer.normalize(letter.toString(), Normalizer.Form.NFKD).lowercase(Locale.ROOT)
                    .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }
                    .forEach { append(it); origins += index }
            }
        }

        /** Where [key] stands in the text, from the beginning of a word. */
        fun place(key: String): IntRange? {
            var at = text.indexOf(key)
            while (at >= 0) {
                if (at == 0 || !text[at - 1].isLetter()) {
                    val end = origins.getOrNull(at + key.length)?.minus(1) ?: original.lastIndex
                    return origins[at]..maxOf(origins[at], end)
                }
                at = text.indexOf(key, at + 1)
            }
            return null
        }
    }
}
