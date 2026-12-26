package com.legitimateapps.dulcet.search

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import java.text.Normalizer
import java.util.Locale

/** Whole-word character ranges in [lyric] that match a word in [query], ignoring case and accents. */
public fun lyricLineMatchRanges(lyric: String, query: String): List<IntRange> {
    val words = wordSpans(query).mapTo(mutableSetOf()) { foldWord(query.substring(it)) }
    if (words.isEmpty()) return emptyList()
    return wordSpans(lyric).filter { foldWord(lyric.substring(it)) in words }
}

/** `Lyrics: “…”` with matched query words bolded, matching DulcetSearchLyric on iPhone. */
public fun highlightedLyricLine(prefix: String, lyric: String, query: String): AnnotatedString {
    val lead = "$prefix: \u201C"
    return buildAnnotatedString {
        append(lead); append(lyric); append('\u201D')
        for (range in lyricLineMatchRanges(lyric, query)) {
            addStyle(SpanStyle(fontWeight = FontWeight.Bold), lead.length + range.first, lead.length + range.last + 1)
        }
    }
}

/** Subtitle read by TalkBack for a search row: appends the raw lyric line when one matched. */
public fun spokenSearchSubtitle(subtitle: String, lyricLine: String?): String =
    if (lyricLine.isNullOrBlank()) subtitle
    else listOf(subtitle, lyricLine).filter { it.isNotBlank() }.joinToString(", ")

private fun wordSpans(text: String): List<IntRange> = buildList {
    var start = -1
    for (i in text.indices) {
        if (text[i].isLetterOrDigit()) { if (start < 0) start = i }
        else if (start >= 0) { add(start until i); start = -1 }
    }
    if (start >= 0) add(start until text.length)
}

private fun foldWord(word: String): String = Normalizer.normalize(word, Normalizer.Form.NFKD)
    .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.lowercase(Locale.ROOT)
