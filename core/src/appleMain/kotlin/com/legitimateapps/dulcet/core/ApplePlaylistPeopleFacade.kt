package com.legitimateapps.dulcet.core

/** [page] is null when it could not be read, never was, or the server keeps one list of playlists. After a refusal it is the page as it was. */
public class ApplePlaylistPeopleOutcome internal constructor(public val page: PlaylistPeoplePage?, public val errorKind: String?)

/** Who is in a playlist (§29.9), through the account's open reader. No Kotlin exception crosses. */
public class ApplePlaylistPeopleClient(private val reader: AppleLibraryReaderClient) {
    /** What this device last read, without a request. */
    public fun cached(playlistId: String, completion: (ApplePlaylistPeopleOutcome) -> Unit): AppleLibraryReaderOperation =
        answer(playlistId, completion) { it.cached(playlistId) }

    public fun read(playlistId: String, completion: (ApplePlaylistPeopleOutcome) -> Unit): AppleLibraryReaderOperation =
        answer(playlistId, completion) { it.read(playlistId) }

    /** [shown] gets the page with the change in it before anything is sent, and [completion] what became of it. */
    public fun change(
        playlistId: String,
        add: List<String>,
        remove: List<String>,
        shown: (PlaylistPeoplePage) -> Unit,
        completion: (ApplePlaylistPeopleOutcome) -> Unit,
    ): AppleLibraryReaderOperation = answer(playlistId, completion) { people ->
        people.change(playlistId, add, remove) { page -> reader.onMain { if (!reader.isClosed) shown(page) } }
    }

    /** The person opened a playlist that was new to them. */
    public fun opened(playlistId: String): AppleLibraryReaderOperation =
        reader.operation<Boolean>({ }, failed = { false }) { session -> session.playlistPeople.opened(playlistId); true }

    private fun answer(
        playlistId: String, completion: (ApplePlaylistPeopleOutcome) -> Unit, work: suspend (PlaylistPeople) -> PlaylistPeoplePage?,
    ): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { ApplePlaylistPeopleOutcome(null, it) }) { session ->
            try {
                ApplePlaylistPeopleOutcome(work(session.playlistPeople), null)
            } catch (failure: LibraryRequestFailure) {
                ApplePlaylistPeopleOutcome(session.playlistPeople.cached(playlistId), failure.error.readerErrorKind())
            }
        }
}
