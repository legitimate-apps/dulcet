package com.legitimateapps.dulcet.search

import com.legitimateapps.dulcet.core.AndroidLibrarySearchRow
import com.legitimateapps.dulcet.core.DiscoverItem
import com.legitimateapps.dulcet.core.DiscoverPublication
import com.legitimateapps.dulcet.core.SearchResultType
import java.text.Normalizer
import java.util.Locale

/**
 * Which outside answers are music the server doesn't have, and in what order: whatever is called exactly what
 * was typed first, then albums, songs and artists, each kind as it was answered. The same rules as on Apple's side.
 */
public object MissingFromServer {
    public const val SHOWN: Int = 6

    /** Fewer letters say too little to ask another service about. */
    private const val LETTERS = 3
    private val kinds = listOf("album", "song", "artist")

    public fun items(publication: DiscoverPublication?, query: String): List<DiscoverItem> {
        val typed = folded(query)
        if (publication == null || typed.isEmpty() || folded(publication.query) != typed) return emptyList()
        val missing = kinds.flatMap { kind ->
            publication.groups.firstOrNull { it.kind == kind }?.page?.items.orEmpty()
                .filter { it.target != null && it.availability.status in setOf("notHeld", "partlyHeld") }
        }
        return missing.sortedBy { folded(it.title) != typed }
    }

    /** Nothing more is coming for this query. */
    public fun isSettled(publication: DiscoverPublication?, query: String): Boolean =
        publication != null && folded(publication.query) == folded(query) && publication.groups.isNotEmpty() &&
            publication.groups.all { !it.loading && (it.page != null || it.error != null) }

    /** The server has an artist or an album of exactly this name: most likely that is what was looked for. */
    public fun isAnswered(rows: List<AndroidLibrarySearchRow>, query: String): Boolean {
        val typed = folded(query)
        return rows.any { it.item.type != SearchResultType.Track && folded(it.item.title) == typed }
    }

    public fun isWorthAsking(query: String): Boolean = folded(query).length >= LETTERS

    /** It was asked and could not say, but may in a moment. */
    public fun isBusy(publication: DiscoverPublication?, query: String): Boolean =
        isSettled(publication, query) && publication?.groups?.any { it.error?.retryable == true } == true

    /** What is on the page keeps its place; what a later answer adds goes under it. */
    public fun inPlace(items: List<DiscoverItem>, shown: List<String>): List<DiscoverItem> {
        val known = items.associateBy { it.id }
        return shown.mapNotNull(known::get) + items.filter { it.id !in shown }
    }

    private fun folded(text: String): String = Normalizer.normalize(text.trim(), Normalizer.Form.NFKD)
        .filter { Character.getType(it) != Character.NON_SPACING_MARK.toInt() }.lowercase(Locale.ROOT)
}
