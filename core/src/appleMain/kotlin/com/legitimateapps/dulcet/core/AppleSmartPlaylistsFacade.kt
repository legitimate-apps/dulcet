package com.legitimateapps.dulcet.core

/** What was asked for, or why it did not come: the rules or the id of a playlist as [text], or a [preview]. */
public class AppleSmartPlaylistOutcome internal constructor(public val text: String?, public val preview: SmartPlaylistPreview?, public val errorKind: String?)

/** Playlists with rules (§29.9), through the account's open reader. No Kotlin exception crosses. */
public class AppleSmartPlaylistsClient(private val reader: AppleLibraryReaderClient) {
    public fun isOffered(completion: (Boolean) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { false }) { session -> session.smartPlaylists.isOffered() }

    public fun rules(playlistId: String, completion: (AppleSmartPlaylistOutcome) -> Unit): AppleLibraryReaderOperation = text(completion) { it.rules(playlistId) }

    public fun preview(rules: String, playlistId: String?, completion: (AppleSmartPlaylistOutcome) -> Unit): AppleLibraryReaderOperation =
        answer(completion) { AppleSmartPlaylistOutcome(null, it.preview(rules, playlistId), null) }

    /** The same [key] makes one playlist, however often it is sent. */
    public fun create(key: String, name: String, rules: String, completion: (AppleSmartPlaylistOutcome) -> Unit): AppleLibraryReaderOperation =
        text(completion) { it.create(key, name, rules) }

    public fun change(playlistId: String, rules: String, completion: (AppleSmartPlaylistOutcome) -> Unit): AppleLibraryReaderOperation =
        text(completion) { it.change(playlistId, rules); playlistId }

    private fun text(completion: (AppleSmartPlaylistOutcome) -> Unit, work: suspend (SmartPlaylists) -> String) =
        answer(completion) { AppleSmartPlaylistOutcome(work(it), null, null) }

    private fun answer(completion: (AppleSmartPlaylistOutcome) -> Unit, work: suspend (SmartPlaylists) -> AppleSmartPlaylistOutcome): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { AppleSmartPlaylistOutcome(null, null, it) }) { session ->
            try {
                work(session.smartPlaylists)
            } catch (failure: LibraryRequestFailure) {
                AppleSmartPlaylistOutcome(null, null, failure.error.readerErrorKind())
            }
        }
}
