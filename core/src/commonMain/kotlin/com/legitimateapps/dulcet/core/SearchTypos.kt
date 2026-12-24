package com.legitimateapps.dulcet.core

/**
 * Typing mistakes in a name search (§18.1). A search that finds hardly anything is filled in with
 * names whose words are a typing mistake away; what matches as typed always comes first.
 *
 * One mistake is a missing, extra or wrong letter, or two neighbouring letters swapped.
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
     * Mistakes between [typed] and [word], or with [asPrefix] the start of [word] (the last word is
     * still being typed), or null when there are more than [limit].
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
            val a = typed[i - 1]
            for (j in 1..m) {
                val b = word[j - 1]
                var cost = minOf(last[j] + 1, row[j - 1] + 1, last[j - 1] + if (a == b) 0 else 1)
                if (i > 1 && j > 1 && a == word[j - 2] && typed[i - 2] == b) cost = minOf(cost, beforeLast[j - 2] + 1)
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
        val found = if (asPrefix) last.min() else last[m]
        return found.takeIf { it <= limit }
    }

    /** Mistakes between one typed word and one word of a name, by the rules above. */
    fun wordMistakes(typed: String, word: String, last: Boolean): Int? {
        if (word == typed || last && word.startsWith(typed)) return 0
        val limit = allowed(typed)
        if (limit == 0 || word.length <= 3) return null
        return mistakes(typed, word, limit) ?: if (last) mistakes(typed, word, limit, asPrefix = true) else null
    }
}

/**
 * A typed name, matched word by word against what a result says about itself. It ranks results
 * whose names do not contain the text as typed; [matchRank] asks it only for those.
 */
internal class TypedName(query: String) {
    val words: List<String> = nameSearchKey(query.trim()).split(' ').filter(String::isNotEmpty)

    /**
     * Null when a typed word is nowhere in [title] or [carried]. When every word is there as typed,
     * spread over the names: [NAMED_RANK] for a title typed whole with the rest beside it ("creep
     * radiohead"), [ALL_WORDS_RANK] for the others. Otherwise from [TYPO_RANK] up: fewer mistakes first,
     * then a name that is the typed one, starts with it, holds it, or only has its words somewhere,
     * the result's own name before one it carries.
     */
    fun rank(title: String, carried: List<String>): Int? {
        if (words.isEmpty()) return null
        val names = ArrayList<List<String>>(1 + carried.size)
        names += nameSearchKey(title).split(' ')
        carried.mapTo(names) { nameSearchKey(it).split(' ') }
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
        if (total == 0) return if (namesAll(title)) NAMED_RANK else ALL_WORDS_RANK
        var place = SCATTERED * 2 + 1
        names.forEachIndexed { index, name -> place = minOf(place, placeIn(name) * 2 + if (index == 0) 0 else 1) }
        return TYPO_RANK + (total - 1) * RANKS_PER_MISTAKE + place
    }

    /** Whether the search begins or ends with the whole of [name], with more beside it: "kid cudi day n nite" holds "Kid Cudi". */
    fun holdsName(name: String): Boolean {
        val whole = nameSearchKey(name).split(' ').filter(String::isNotEmpty)
        return listOf(whole, whole.drop(1).takeIf { whole.firstOrNull() == "the" }.orEmpty()).any {
            it.isNotEmpty() && it.size < words.size && (words.take(it.size) == it || words.takeLast(it.size) == it)
        }
    }

    /** Whether nothing of [title] is left untyped. */
    fun namesWhole(title: String): Boolean = nameSearchKey(title).split(' ').all { it in words || it.startsWith(words.last()) }

    /** Whether the title is typed in full, up to what stands behind it: "(Remastered)", "[Live]", "/ Arpeggi", "- Demo". */
    private fun namesAll(title: String): Boolean {
        val name = nameSearchKey(title.split(TITLE_END, limit = 2).first().ifBlank { title }).split(' ')
        val from = if (name.size > 1 && name[0] == "the" && "the" !in words) 1 else 0
        return (from until name.size).all { name[it] in words || name[it].startsWith(words.last()) }
    }

    private fun placeIn(name: List<String>): Int {
        // "beetles" is all of "The Beatles".
        val start = if (name.size > 1 && name[0] == "the" && words[0] != "the") 1 else 0
        for (from in start..name.size - words.size) {
            val matches = words.indices.all { SearchTypos.wordMistakes(words[it], name[from + it], it == words.lastIndex) != null }
            if (!matches) continue
            if (from > start) return 2
            val whole = name.size - start == words.size &&
                name.last().let { it == words.last() || SearchTypos.mistakes(words.last(), it, SearchTypos.allowed(words.last())) != null }
            return if (whole) 0 else 1
        }
        return SCATTERED
    }

    companion object {
        const val NAMED_RANK = 8
        const val ALL_WORDS_RANK = 9

        /** An artist the search begins or ends with, where nothing holds all of it ([holdsName]). */
        const val HELD_NAME_RANK = 10

        /** The server returned it and nothing here says why. */
        const val UNEXPLAINED_RANK = 11
        const val TYPO_RANK = 12
        const val RANKS_PER_MISTAKE = 8
        private const val SCATTERED = 3
        private val TITLE_END = Regex("""[(\[/]| - """)
    }
}

/**
 * Every distinct name this device has seen, in memory, and the words they are made of. A mistyped
 * word is compared with the words, not with every row of the library, and the names that hold the
 * words it may stand for are then read by index. Filled from the seen-cache in steps
 * ([BoundSeenCache.learnSearchNames]) and kept up with it by row id.
 *
 * Names are in the form the cache's normalized columns hold ([normalizeSearchText]).
 */
internal class SearchNames {
    private val names = ArrayList<String>()
    private val seen = HashSet<String>()
    private val places = HashMap<String, Int>()
    private val words = ArrayList<String>()
    private var letters = LongArray(1024)
    private val holders = ArrayList<IntArray>()
    private var holderCounts = IntArray(1024)

    val isEmpty: Boolean get() = names.isEmpty()
    val wordCount: Int get() = words.size

    fun add(name: String) {
        if (!seen.add(name)) return
        val index = names.size
        names += name
        for (word in nameSearchKey(name).split(' ')) {
            if (word.isEmpty()) continue
            val place = places.getOrPut(word) {
                if (words.size == letters.size) {
                    letters = letters.copyOf(words.size * 2)
                    holderCounts = holderCounts.copyOf(words.size * 2)
                }
                letters[words.size] = lettersOf(word)
                words += word
                holders += IntArray(1)
                words.lastIndex
            }
            val count = holderCounts[place]
            var held = holders[place]
            if (count > 0 && held[count - 1] == index) continue // "New York, New York"
            if (count == held.size) {
                held = held.copyOf(count * 2)
                holders[place] = held
            }
            held[count] = index
            holderCounts[place] = count + 1
        }
    }

    /** How many names hold [word]. */
    fun uses(word: String): Int = places[word]?.let { holderCounts[it] } ?: 0

    /** Up to [limit] names that hold one of [among], artists' names first: they are read first. */
    fun holding(among: List<String>, limit: Int): List<String> {
        val found = LinkedHashSet<Int>()
        for (word in among) {
            val place = places[word] ?: continue
            for (at in 0 until holderCounts[place]) {
                if (found.size == limit) break
                found += holders[place][at]
            }
        }
        return found.map(names::get)
    }

    /** The known words nearest to a mistyped one: fewest mistakes, whole words before word starts, then the most used. */
    fun near(typed: String, last: Boolean, limit: Int): List<String> {
        val allowed = SearchTypos.allowed(typed)
        if (allowed == 0) return emptyList()
        val typedLetters = lettersOf(typed)
        val found = ArrayList<IntArray>()
        for (place in words.indices) {
            // Every typed letter the word lacks is a mistake of its own; this rules out almost all words.
            if ((typedLetters and letters[place].inv()).countOneBits() > allowed) continue
            val word = words[place]
            if (word.length < typed.length - allowed || word.length <= 3 ||
                !last && word.length > typed.length + allowed || word == typed
            ) continue
            val whole = SearchTypos.mistakes(typed, word, allowed)
            val mistakes = whole ?: (if (last) SearchTypos.mistakes(typed, word, allowed, asPrefix = true) else null) ?: continue
            found += intArrayOf(mistakes, if (whole != null) 0 else 1, place)
        }
        return found.sortedWith(compareBy({ it[0] }, { it[1] }, { -holderCounts[it[2]] }, { words[it[2]] }))
            .take(limit).map { words[it[2]] }
    }

    private fun lettersOf(word: String): Long = word.fold(0L) { bits, c -> bits or (1L shl (c.code and 63)) }
}
