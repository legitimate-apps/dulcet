package com.legitimateapps.dulcet.core

/**
 * What a person sorts their playlists into (§29.9), through the account's open reader. Every change shows on the open
 * lists at once, with the folders beside the playlists, and is sent when there is a connection. No Kotlin exception crosses.
 */
public class ApplePlaylistFoldersClient(private val reader: AppleLibraryReaderClient) {
    /** [completion] gets the new folder's id, or null where the server keeps none. */
    public fun create(name: String, parent: String?, playlistIds: List<String>, completion: (String?) -> Unit): AppleLibraryReaderOperation =
        reader.operation(completion, failed = { null }) { session ->
            session.playlistFolders.create(name, parent)?.also { id -> if (playlistIds.isNotEmpty()) session.playlistFolders.put(playlistIds, id) }
        }

    public fun rename(id: String, name: String): AppleLibraryReaderOperation = change { it.rename(id, name) }

    /** Into [parent], or to the top. */
    public fun move(id: String, parent: String?): AppleLibraryReaderOperation = change { it.move(id, parent) }

    /** What is in it moves up to where it is. */
    public fun delete(id: String): AppleLibraryReaderOperation = change { it.delete(id) }

    /** Into [folder], or into none. */
    public fun put(playlistIds: List<String>, folder: String?): AppleLibraryReaderOperation = change { it.put(playlistIds, folder) }

    /** Tells once for each folder that the server left where it was. */
    public fun onRefusal(told: (PlaylistFolderRefusal) -> Unit): AppleLibraryReaderOperation =
        change { folders -> folders.addRefusalListener { refusal -> reader.onMain { if (!reader.isClosed) told(refusal) } } }

    private fun change(work: (PlaylistFolders) -> Unit): AppleLibraryReaderOperation =
        reader.operation<Boolean>({ }, failed = { false }) { session -> work(session.playlistFolders); true }
}
