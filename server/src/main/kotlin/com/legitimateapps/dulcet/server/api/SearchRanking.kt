package com.legitimateapps.dulcet.server.api

/**
 * How well a name answers a search, and which typing mistakes are forgiven. The apps rank what is on
 * the device by the same rules (core `Search.kt` and `SearchTypos.kt`, spec §18.1), and both run the
 * same table of cases, so change them together.
 */
internal object SearchTypos {
    /** A search with this many rows of its own is left alone. */
    const val ENOUGH_ROWS = 3

    /** Mistakes allowed in a typed word. A number is taken as typed: 1989 is not a slip for 1988. */
    fun allowed(typed: String): Int = when {
        typed.length <= 3 || typed.any(Char::isDigit) -> 0
        typed.length <= 7 -> 1
        else -> 2
    }

    /**
     * Mistakes between [typed] and [word]: a missing, extra or wrong letter, or two neighbours swapped.
     * With [asPrefix] only the start of [word] counts. Null when there are more than [limit].
     */
    fun mistakes(typed: String, word: String, limit: Int, asPrefix: Boolean = false): Int? {
        val n = typed.length
        val m = if (asPrefix) minOf(word.length, n + limit) else word.length
        if (n - m > limit || (!asPrefix && m - n > limit)) return null
        var beforeLast = IntArray(m + 1)
        var last = IntArray(m + 1) { it }
        var row = IntArray(m + 1)
        for (i in 1..n) {
            row[0] = i
            var least = i
            for (j in 1..m) {
                var cost = minOf(last[j] + 1, row[j - 1] + 1, last[j - 1] + if (typed[i - 1] == word[j - 1]) 0 else 1)
                if (i > 1 && j > 1 && typed[i - 1] == word[j - 2] && typed[i - 2] == word[j - 1]) cost = minOf(cost, beforeLast[j - 2] + 1)
                row[j] = cost
                if (cost < least) least = cost
            }
            // A swap can still reach back one row, so give up only a full step beyond the limit.
            if (least > limit + 1) return null
            val spare = beforeLast
            beforeLast = last
            last = row
            row = spare
        }
        return (if (asPrefix) last.min() else last[m]).takeIf { it <= limit }
    }

    fun wordMistakes(typed: String, word: String, last: Boolean): Int? {
        if (word == typed || last && word.startsWith(typed)) return 0
        val limit = allowed(typed)
        if (limit == 0 || word.length <= 3) return null
        return mistakes(typed, word, limit) ?: if (last) mistakes(typed, word, limit, asPrefix = true) else null
    }
}

/** Ranks the names stored by [NameSearch] for one search, 0 the best. */
internal class NameRank(private val words: List<String>) {
    private val query = words.joinToString(" ")
    private val compact = words.joinToString("")

    /**
     * The match, exact, start, start of a word, inside a word, doubled, plus one when it is on the
     * album or a credit and not the row's own name ([isCarried]). After these come names holding all
     * words apart, then what matches for no visible reason, then typing mistakes. Null when a typed
     * word is nowhere in the row, not even mistyped, and [literal] is false.
     */
    fun of(names: String, literal: Boolean): Int? {
        var ownEnd = names.indexOf(NameSearch.FIELD)
        if (ownEnd < 0) ownEnd = names.length
        val own = tier(names, 0, ownEnd)
        val carried = if (ownEnd < names.length) tier(names, ownEnd + 1, names.length) else NONE
        if (minOf(own, carried) != NONE) return if (own <= carried) own * 2 else carried * 2 + 1
        return byWords(names.substring(0, ownEnd), names.substring(minOf(ownEnd + 1, names.length))) ?: UNEXPLAINED.takeIf { literal }
    }

    /** The best tier of the names between [from] and [to]. */
    private fun tier(names: String, from: Int, to: Int): Int {
        var best = NONE
        var start = from
        while (start < to) {
            var end = start
            while (end < to && names[end] != NameSearch.FIELD && names[end] != NameSearch.JOINED) end++
            var at = names.indexOf(query, start)
            if (at == start && at + query.length <= end) best = minOf(best, if (at + query.length == end) 0 else 1)
            while (best > 2 && at >= 0 && at + query.length <= end) {
                best = if (!names[at - 1].isLetterOrDigit()) 2 else 3
                at = names.indexOf(query, at + 1)
            }
            if (best > 0 && sameWithoutSpaces(names, start, end)) best = 0
            start = end + 1
        }
        return best
    }

    private fun sameWithoutSpaces(names: String, from: Int, to: Int): Boolean {
        if (to - from < compact.length) return false
        var at = 0
        for (i in from until to) {
            if (names[i] == ' ') continue
            if (at == compact.length || names[i] != compact[at]) return false
            at++
        }
        return at == compact.length
    }

    private fun byWords(own: String, carried: String): Int? {
        fun split(fields: String) = fields.split(NameSearch.FIELD, NameSearch.JOINED).filter(String::isNotEmpty).map { it.split(' ') }
        val mine = split(own)
        val names = mine + split(carried)
        var total = 0
        words.forEachIndexed { at, typed ->
            var best = Int.MAX_VALUE
            for (name in names) for (word in name) {
                if (best == 0) break
                SearchTypos.wordMistakes(typed, word, at == words.lastIndex)?.let { best = minOf(best, it) }
            }
            if (best == Int.MAX_VALUE) return null
            total += best
        }
        if (total == 0) return ALL_WORDS
        var place = SCATTERED * 2 + 1
        names.forEachIndexed { index, name -> place = minOf(place, placeIn(name) * 2 + if (index < mine.size) 0 else 1) }
        return TYPO + (total - 1) * RANKS_PER_MISTAKE + place
    }

    private fun placeIn(name: List<String>): Int {
        // "beetles" is all of "The Beatles".
        val start = if (name.size > 1 && name[0] == "the" && words[0] != "the") 1 else 0
        for (from in start..name.size - words.size) {
            if (!words.indices.all { SearchTypos.wordMistakes(words[it], name[from + it], it == words.lastIndex) != null }) continue
            if (from > start) return 2
            val whole = name.size - start == words.size &&
                name.last().let { it == words.last() || SearchTypos.mistakes(words.last(), it, SearchTypos.allowed(words.last())) != null }
            return if (whole) 0 else 1
        }
        return SCATTERED
    }

    companion object {
        private const val NONE = 4
        private const val ALL_WORDS = 8
        private const val UNEXPLAINED = 9
        private const val TYPO = 10
        private const val RANKS_PER_MISTAKE = 8
        private const val SCATTERED = 3

        /** Whether rows of this rank only carry the name searched for: an artist's songs, not a song of that title. */
        fun isCarried(rank: Int) = rank != ALL_WORDS && rank % 2 == 1
    }
}

/**
 * Every word in the stored names and the rows it is in, in memory, so that a mistyped word is
 * compared with words, not with every row, and the rows are then read by id. It only suggests where
 * to look: a row renamed or gone since is read as it is now, and no longer matches.
 */
internal class KnownWords {
    private class Posting(val word: String, val letters: Long) {
        val ids = ArrayList<String>(1)
    }

    private var tables = HashMap<String, LinkedHashMap<String, Posting>>()

    @Synchronized fun replace(other: KnownWords) { tables = other.tables }

    private inline fun eachWord(names: String, visit: (String) -> Unit) {
        var start = 0
        while (start < names.length) {
            var end = start
            while (end < names.length && names[end] != ' ' && names[end] != NameSearch.FIELD && names[end] != NameSearch.JOINED) end++
            if (end - start > 3) visit(names.substring(start, end))
            start = end + 1
        }
    }

    fun add(table: String, id: String, names: String) {
        val words = tables.getOrPut(table) { LinkedHashMap() }
        eachWord(names) { word ->
            val ids = words.getOrPut(word) { Posting(word, lettersOf(word)) }.ids
            if (ids.lastOrNull() != id) ids.add(id)
        }
    }

    class Change(val table: String, val id: String, val before: String?, val after: String?)

    @Synchronized fun update(changes: List<Change>) {
        for (change in changes) {
            val words = tables.getOrPut(change.table) { LinkedHashMap() }
            val before = HashSet<String>()
            val after = LinkedHashSet<String>()
            change.before?.let { eachWord(it) { word -> before.add(word) } }
            change.after?.let { eachWord(it) { word -> after.add(word) } }
            // A credit or another field can change without changing a word's place among ties.
            for (word in before) {
                if (after.remove(word)) continue
                val ids = words[word]?.ids ?: continue
                ids.remove(change.id)
                if (ids.isEmpty()) words.remove(word)
            }
            for (word in after) words.getOrPut(word) { Posting(word, lettersOf(word)) }.ids.add(change.id)
        }
    }

    /**
     * Ids of rows of [table] that may hold all of [typed], some mistyped: those with the rarest of
     * its words, or a word a mistake away from it, the nearest words first. At most [limit].
     */
    @Synchronized fun near(table: String, typed: List<String>, limit: Int): List<String> {
        val words = tables[table]?.values ?: return emptyList()
        val places = typed.withIndex().filter { SearchTypos.allowed(it.value) > 0 }
            .map { (at, word) -> near(words, word, at == typed.lastIndex) }.minByOrNull { near -> near.sumOf { it.ids.size } }.orEmpty()
        val found = LinkedHashSet<String>()
        for (place in places) for (id in place.ids) {
            if (found.size == limit) return found.toList()
            found += id
        }
        return found.toList()
    }

    private fun near(words: Collection<Posting>, typed: String, last: Boolean): List<Posting> {
        val allowed = SearchTypos.allowed(typed)
        val typedLetters = lettersOf(typed)
        val found = ArrayList<Pair<Int, Posting>>()
        for (posting in words) {
            // Every typed letter the word lacks is a mistake of its own; this rules out almost all words.
            if (java.lang.Long.bitCount(typedLetters and posting.letters.inv()) > allowed) continue
            val word = posting.word
            if (word.length < typed.length - allowed || !last && word.length > typed.length + allowed) continue
            SearchTypos.wordMistakes(typed, word, last)?.let { found.add(it to posting) }
        }
        return found.sortedWith(compareBy({ it.first }, { -it.second.ids.size })).map { it.second }
    }

    private fun lettersOf(word: String): Long = word.fold(0L) { bits, c -> bits or (1L shl (c.code and 63)) }
}
