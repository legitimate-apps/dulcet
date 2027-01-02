package com.legitimateapps.dulcet.search

import android.app.Activity
import android.content.Context
import android.content.Intent
import com.legitimateapps.dulcet.core.AndroidLibrarySearchPublication
import com.legitimateapps.dulcet.core.AndroidLibrarySearchRow
import com.legitimateapps.dulcet.core.AndroidLibrarySearchScope
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.core.SearchResultItem
import com.legitimateapps.dulcet.core.SearchResultType
import com.legitimateapps.dulcet.AndroidAccountCredentialStore
import com.legitimateapps.dulcet.playback.PlaybackBinding
import com.legitimateapps.dulcet.playback.PlaybackIntents
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

public data class SearchAccount(
    val providerInstanceId: String,
    val normalizedBaseUrl: String,
    val username: String,
    val password: String,
    val allowLocalHttp: Boolean,
) {
    init {
        require(providerInstanceId.isNotBlank())
        require(normalizedBaseUrl.isNotBlank())
    }

    override fun toString(): String = "SearchAccount(<redacted>)"
}

/**
 * What a search screen draws. [query] is the text as typed, updated on every keystroke; [rows] and
 * [scope] are the core's latest publication (§16.15), which may answer a slightly older keystroke
 * until the next one arrives. The scope is never inferred here: it is the core's.
 */
public data class SearchUiState(
    val query: String = "",
    val rows: List<AndroidLibrarySearchRow> = emptyList(),
    /** Null before the first publication. */
    val scope: AndroidLibrarySearchScope? = null,
    /** The query [rows] answer. */
    val answered: String = "",
    /** The core's word that the server's answer to [answered] is still coming. */
    val serverPending: Boolean = false,
    /** One of [rows] has every word of the query, or nearly. */
    val holdsAllWords: Boolean = true,
    /** Which library the person chose to search. */
    val place: SearchPlace = SearchPlace.ServerLibrary,
    /** My Library was asked and has nothing, so [rows] are the server's. */
    val serverInstead: Boolean = false,
) {
    val results: List<SearchResultItem> get() = rows.map { it.item }

    /**
     * The server's answer is still coming; the core decides, including for a query too short to send. Until it has
     * said anything about what is in the field now, its last word was about fewer letters.
     */
    val isLoading: Boolean get() = serverPending || scope != null && query.isNotBlank() && answered.trim() != query.trim()

    val error: DomainError? get() = (scope as? AndroidLibrarySearchScope.DeviceServerFailed)?.error

    override fun toString(): String =
        "SearchUiState(query=<redacted>, results=${rows.size}, scope=${scope?.let { it::class.simpleName }})"
}

/** The two libraries a search looks in, where the server keeps a library for each person. */
public enum class SearchPlace { MyLibrary, ServerLibrary }

/**
 * What a search screen says when it has no row to draw and is not waiting (§16.15), the same on the
 * phone and the TV, and the same as Apple says for the same scope.
 */
public sealed interface SearchEmptyState {
    /** The server answered and nothing matches. */
    public data object NoMatches : SearchEmptyState

    /** Offline, and nothing this device has seen matches: said of this device, never of the server. */
    public data object NoMatchesOnDevice : SearchEmptyState

    /**
     * The search failed and nothing on this device matches: Try Again. [error] is the server's
     * (a timeout included), or null when the reader itself failed — Try Again then retries its setup.
     */
    public data class Failed(val error: DomainError?) : SearchEmptyState
}

/**
 * The statement a screen makes in place of rows, or null while it has rows, a blank query, a
 * server answer still coming, or no publication yet. A failed or offline search is never "no
 * matches": the server was not heard from, so only the device is said to have none. A reader that
 * failed is a failure too, with Try Again ([SearchSourceHandle.refresh] retries its setup).
 */
public val SearchUiState.emptyState: SearchEmptyState?
    get() {
        if (query.isBlank() || rows.isNotEmpty() || isLoading) return null
        return when (val current = scope) {
            null -> null
            AndroidLibrarySearchScope.ReaderFailed -> SearchEmptyState.Failed(null)
            AndroidLibrarySearchScope.ServerAndDevice, AndroidLibrarySearchScope.DeviceWhileServerPending ->
                SearchEmptyState.NoMatches
            // One letter is where a word starts, and the server wasn't asked about it.
            is AndroidLibrarySearchScope.DeviceOffline -> SearchEmptyState.NoMatchesOnDevice.takeIf { query.trim().length > 1 }
            is AndroidLibrarySearchScope.DeviceServerFailed -> SearchEmptyState.Failed(current.error)
        }
    }

/** A search screen's state, for tests: rows carry catalog ids and titles, never account data. */
public val SearchObservation: androidx.compose.ui.semantics.SemanticsPropertyKey<SearchUiState> =
    androidx.compose.ui.semantics.SemanticsPropertyKey("SearchObservation")

/**
 * Where a search screen's publications come from: the account's reader in production
 * ([AndroidLibrarySearchSource]). The core owns the debounce, the two-character minimum, the merge,
 * the ranking and the scope; a source only delivers its publications, on the main thread.
 */
public fun interface SearchSource {
    public fun open(listener: (AndroidLibrarySearchPublication) -> Unit): SearchSourceHandle

    /** The same search of My Library alone, or null from a source that has none. */
    public fun openMyLibrary(listener: (AndroidLibrarySearchPublication) -> Unit): SearchSourceHandle? = null
}

public interface SearchSourceHandle {
    public fun updateQuery(text: String)
    public fun refresh()
    public fun close()
    public val recentSearchError: String? get() = null
    public fun recentSearches(completion: (List<String>) -> Unit) { completion(emptyList()) }
    public fun recordSearch(text: String) {}
    public fun clearRecentSearches() {}
}

/**
 * Shared phone/TV search state over one [SearchSource]. The server's search always runs, so that My Library can
 * show what the server has when it has nothing itself; My Library's is opened when the person first turns to it.
 */
public class SearchPresenter(
    private val account: SearchAccount,
    private val source: SearchSource,
) : AutoCloseable {
    private val mutableState = MutableStateFlow(SearchUiState())
    public val state: StateFlow<SearchUiState> = mutableState.asStateFlow()
    private var closed = false
    private val mutableRecents = MutableStateFlow<List<String>>(emptyList())
    public val recents: StateFlow<List<String>> = mutableRecents.asStateFlow()
    private val mutableRecentError = MutableStateFlow<String?>(null)
    public val recentSearchError: StateFlow<String?> = mutableRecentError.asStateFlow()
    private var historyRead = 0L

    private var ofServer: AndroidLibrarySearchPublication? = null
    private var ofMine: AndroidLibrarySearchPublication? = null
    private var mine: SearchSourceHandle? = null

    private val handle: SearchSourceHandle = source.open { publication ->
        ofServer = publication
        show()
    }

    private fun show() {
        if (closed) return
        mutableState.update { state ->
            val own = ofMine.takeIf { state.place == SearchPlace.MyLibrary }
            // Only an answer to what is in the field now says that My Library has nothing.
            val nothing = own != null && own.rows.isEmpty() && !own.serverPending && own.query.trim() == state.query.trim()
            val shown = (if (state.place == SearchPlace.ServerLibrary || nothing) ofServer else own)
                ?: return@update state.copy(rows = emptyList(), scope = null, answered = "", serverPending = false, holdsAllWords = true, serverInstead = false)
            state.copy(rows = shown.rows, scope = shown.scope, answered = shown.query, serverPending = shown.serverPending, holdsAllWords = shown.holdsAllWords,
                serverInstead = nothing && shown.rows.isNotEmpty())
        }
    }

    /** Turns to the other library with the same text. */
    public fun show(place: SearchPlace) {
        if (closed || place == mutableState.value.place) return
        if (place == SearchPlace.MyLibrary && mine == null) {
            mine = source.openMyLibrary { publication ->
                ofMine = publication
                show()
            } ?: return
            mine?.updateQuery(mutableState.value.query)
        }
        mutableState.update { it.copy(place = place) }
        show()
    }

    init { refreshRecents() }

    private fun refreshRecents() {
        val read = ++historyRead
        handle.recentSearches {
            if (!closed && read == historyRead) {
                mutableRecents.value = it
                mutableRecentError.value = handle.recentSearchError
            }
        }
    }

    /** A deliberate search or result activation, rather than every intermediate keystroke. */
    public fun commitQuery() {
        if (closed || mutableState.value.query.isBlank()) return
        handle.recordSearch(mutableState.value.query)
        refreshRecents()
    }

    public fun clearRecents() {
        if (closed) return
        handle.clearRecentSearches()
        refreshRecents()
    }

    public fun updateQuery(value: String) {
        if (closed) return
        mutableState.update { it.copy(query = value) }
        handle.updateQuery(value)
        mine?.updateQuery(value)
    }

    /** Runs the current query again. */
    public fun refresh() {
        if (closed) return
        handle.refresh()
        mine?.refresh()
    }

    override fun close() {
        if (closed) return
        closed = true
        handle.close()
        mine?.close()
    }
}

/**
 * What activating a search result does, the same in both shells: an album or an artist opens the
 * library's own detail screen for it ([openAlbum], [openArtist], given the opaque raw id), and a track
 * plays through this app's own non-exported player entry ([PlaybackIntents.playTrack]), which carries
 * opaque identity only. No result opens a screen of its own.
 */
public class SearchActivation(
    private val context: Context,
    private val openAlbum: (String) -> Unit,
    private val openArtist: (String) -> Unit,
    private val playback: PlaybackBinding? = null,
) {
    public fun activate(result: SearchResultItem) {
        when (result.type) {
            SearchResultType.Album -> openAlbum(result.id.rawId)
            SearchResultType.Artist -> openArtist(result.id.rawId)
            SearchResultType.Track -> {
                val provider = result.id.providerInstanceId
                val intent = PlaybackIntents.playTrack(context, provider, result.id.rawId, result.title)
                if (playback != null) {
                    playback.play(provider, result.title) { it.playSong(provider, result.id.rawId, result.title) }
                    intent.putExtra(PlaybackIntents.ALREADY_REQUESTED, true)
                }
                if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
        }
    }
}

public interface SearchHostDependencies {
    public fun loadAccount(context: Context): SearchAccount?
    /** [foreground]: whether the host is in the foreground now, read from its lifecycle. */
    public fun createPresenter(account: SearchAccount, context: Context, foreground: Boolean): SearchPresenter
}

public interface SearchHostDependencyOwner {
    public val searchHostDependencies: SearchHostDependencies
}

public object ProductionSearchHostDependencies : SearchHostDependencies {
    override fun loadAccount(context: Context): SearchAccount? =
        AndroidAccountCredentialStore(context).load()?.let { account ->
            SearchAccount(
                providerInstanceId = account.id,
                normalizedBaseUrl = account.serverUrl,
                username = account.username,
                password = account.password,
                allowLocalHttp = account.allowLocalHttp,
            )
        }

    override fun createPresenter(account: SearchAccount, context: Context, foreground: Boolean): SearchPresenter =
        SearchPresenter(account, AndroidLibrarySearchSource(context, account, foreground))
}
