package com.legitimateapps.dulcet.core

internal expect fun compatibilityDecomposed(value: String): String

internal fun normalizeSearchText(value: String): String = foldSearchCase(compatibilityDecomposed(value))
    .filterNot { character ->
        character.category == CharCategory.NON_SPACING_MARK ||
            character.category == CharCategory.COMBINING_SPACING_MARK ||
            character.category == CharCategory.ENCLOSING_MARK
    }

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
