package com.legitimateapps.dulcet.search

import android.content.Context
import com.legitimateapps.dulcet.core.AndroidLibraryReader
import com.legitimateapps.dulcet.core.AndroidLibrarySearchPublication
import com.legitimateapps.dulcet.library.toReaderAccount

/**
 * Production search: a `LibrarySearchSession` of the account's one reader (spec §16.15), so the
 * device half searches what this device has seen, the server half is `search3`, and every
 * publication carries the core's scope — `serverAndDevice`, `deviceWhileServerPending`,
 * `deviceOffline` with the seen-cache's counts, or `deviceServerFailed` with its kind. The reader is
 * shared with the library screens, so search follows the same reachability and favourites.
 * [foreground] is whether the host is in the foreground now, for the reader if this creates it; the
 * host's library session reports every change after that.
 */
public class AndroidLibrarySearchSource(context: Context, account: SearchAccount, foreground: Boolean) : SearchSource {
    private val reader = AndroidLibraryReader.forAccount(context, account.toReaderAccount(), foreground)

    override fun open(listener: (AndroidLibrarySearchPublication) -> Unit): SearchSourceHandle = open(false, listener)

    override fun openMyLibrary(listener: (AndroidLibrarySearchPublication) -> Unit): SearchSourceHandle = open(true, listener)

    private fun open(inMyLibrary: Boolean, listener: (AndroidLibrarySearchPublication) -> Unit): SearchSourceHandle {
        val search = reader.openSearch(inMyLibrary, listener)
        return object : SearchSourceHandle {
            override var recentSearchError: String? = null
                private set
            override fun updateQuery(text: String) = search.updateQuery(text)
            override fun refresh() = search.refresh()
            override fun close() = search.close()
            override fun recentSearches(completion: (List<String>) -> Unit) {
                reader.libraryDepthState { state ->
                    recentSearchError = state.errorKind
                    completion((0 until state.recentSearchCount).map(state::recentSearch))
                }
            }
            override fun recordSearch(text: String) { reader.recordSearch(text) }
            override fun clearRecentSearches() { reader.clearRecentSearches() }
        }
    }
}
