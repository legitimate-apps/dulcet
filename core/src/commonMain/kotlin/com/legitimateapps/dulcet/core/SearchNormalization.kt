package com.legitimateapps.dulcet.core

internal expect fun compatibilityDecomposed(value: String): String

internal fun normalizeSearchText(value: String): String {
    // ASCII has nothing to decompose and no marks, and folds to its lower case.
    if (value.all { it.code < 128 }) return value.lowercase()
    return foldSearchCase(compatibilityDecomposed(value)).filterNot { character ->
        character.category == CharCategory.NON_SPACING_MARK ||
            character.category == CharCategory.COMBINING_SPACING_MARK ||
            character.category == CharCategory.ENCLOSING_MARK
    }
}

private val WHITESPACE_RUN = Regex("\\s+")

private val IGNORED_CATALOG_SORT_ARTICLES = listOf("The ", "El ", "La ", "Los ", "Las ", "Le ", "Les ")

internal fun stripCatalogArticle(value: String): String {
    val trimmed = value.trim()
    for (article in IGNORED_CATALOG_SORT_ARTICLES) {
        if (trimmed.length > article.length && trimmed.startsWith(article, ignoreCase = true)) {
            return trimmed.substring(article.length).trimStart()
        }
    }
    return trimmed
}

/**
 * True when [value]'s first non-whitespace character is a letter in any Unicode script.
 * BMP characters use [Char.isLetter]; supplementary-plane characters check Unicode script ranges
 * so emoji and symbols stay after Z while supplementary-plane scripts sort with letters.
 */
internal fun startsWithCatalogLetter(value: String): Boolean {
    val trimmed = value.trimStart()
    if (trimmed.isEmpty()) return false
    val first = trimmed[0]
    if (!first.isHighSurrogate()) return first.isLetter()
    if (trimmed.length < 2 || !trimmed[1].isLowSurrogate()) return false
    val cp = 0x10000 + ((first.code - 0xD800) shl 10) + (trimmed[1].code - 0xDC00)
    return cp in 0x10000..0x104FF ||
        cp in 0x10500..0x10C4F ||
        cp in 0x10D00..0x11FFF ||
        cp in 0x12000..0x123FF ||
        cp in 0x13000..0x16FFF ||
        cp in 0x17000..0x18DFF ||
        cp in 0x1B000..0x1BC9F ||
        cp in 0x1E000..0x1EEFF ||
        cp in 0x20000..0x3FFFF
}

/**
 * Sort key matching Dulcet Server's alphabetical catalog order: letters of any script first
 * (accents and case folded via [normalizeSearchText]), then numbers and signs keeping their
 * existing order among themselves.
 */
internal fun catalogSortKey(value: String, stripArticles: Boolean = false): String {
    val effective = if (stripArticles) stripCatalogArticle(value) else value.trim()
    var folded = normalizeSearchText(effective)
    // Nearly every name has single plain spaces only, and the expression costs more than the rest of the key.
    if (folded.indices.any { folded[it].isWhitespace() && (folded[it] != ' ' || it == 0 || folded[it - 1] == ' ') }) {
        folded = folded.replace(WHITESPACE_RUN, " ")
    }
    return (if (startsWithCatalogLetter(effective)) "0" else "1") + folded.trim()
}

/** In the catalog's alphabetical order, then by id. Each key is made once a row, not once a comparison. */
internal inline fun <T> Iterable<T>.sortedByCatalogKey(stripArticles: Boolean, name: (T) -> String, id: (T) -> String): List<T> =
    map { Triple(catalogSortKey(name(it), stripArticles), id(it), it) }
        .sortedWith(compareBy<Triple<String, String, T>> { it.first }.thenBy { it.second })
        .map { it.third }

// Keep identity, ordering and exact credit comparisons on their original fold.
internal fun nameSearchKey(value: String): String {
    // Plain ASCII needs neither platform decomposition nor full Unicode case folding.
    if (value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ' ' } &&
        !value.startsWith(' ') && !value.endsWith(' ') && "  " !in value) return value.lowercase()
    val folded = normalizeSearchText(value.replace("´", ""))
    val key = buildString(folded.length) {
        fun space() {
            if (isNotEmpty() && last() != ' ') append(' ')
        }
        folded.forEachIndexed { index, c ->
            when {
                c in "'’‘‛ʼʻ`′." -> Unit
                c.isLetterOrDigit() -> append(c)
                c == '&' -> {
                    space()
                    append("and ")
                }
                c == '$' && (folded.getOrNull(index - 1)?.isLetter() == true ||
                    folded.getOrNull(index + 1)?.isLetter() == true) -> append('s')
                c == '!' && folded.getOrNull(index - 1)?.isLetter() == true &&
                    folded.getOrNull(index + 1)?.isLetter() == true -> append('i')
                else -> space()
            }
        }
    }.trimEnd()
    return key.ifEmpty { normalizeSearchText(value) }
}

internal fun String.sameName(query: String): Boolean =
    this == query || replace(" ", "") == query.replace(" ", "")

// Check a required literal first. These five letters can also come from &, $ or !.
// A missing literal yields the empty string, which SQLite finds in every non-null key.
internal class NameQuery(val text: String) {
    val anchor = text.firstOrNull { it.isLetterOrDigit() && it !in "andis" }?.toString().orEmpty()
    val compact = text.replace(" ", "")
    val pattern = nameSearchPattern(text)
}

// The gapped pattern is only a fallback for punctuation and exact space joins.
// Allow gaps for punctuation, then verify against the original name. Bound GLOB
// complexity even for long pasted queries. Escape metacharacters for symbol-only names.
private fun nameSearchPattern(query: String): String = buildString {
    append('*')
    val letters = query.filter { it.isLetterOrDigit() }.take(6)
    if (letters.isEmpty()) {
        append(query.take(8).replace("[", "[[]").replace("*", "[*]").replace("?", "[?]"))
        append('*')
    }
    for (c in letters) {
        when (c) {
            'i' -> append("[i!]")
            's' -> append("[s$]")
            else -> append(c)
        }
        append('*')
    }
}
