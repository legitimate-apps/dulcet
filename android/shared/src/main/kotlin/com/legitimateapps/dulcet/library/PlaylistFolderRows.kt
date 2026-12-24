package com.legitimateapps.dulcet.library

import com.legitimateapps.dulcet.core.AndroidLibraryItem
import com.legitimateapps.dulcet.core.AndroidLibraryPublication

/**
 * What one page of playlists lists (spec §29.9): the folders on it by name, then the playlists there in the
 * list's own order. [isGone]: the page is a folder's, and the person has no such folder any more.
 */
public data class PlaylistFolderRows(
    val title: String?,
    val folders: List<Folder>,
    val playlists: List<AndroidLibraryItem.Playlist>,
    val isGone: Boolean = false,
) {
    /** [playlistCount] counts those in its own folders too. */
    public data class Folder(val id: String, val name: String, val playlistCount: Int)
}

/** The page of [folder], or of all of them; something [typed] there looks through every folder. */
public fun AndroidLibraryPublication?.playlistRows(folder: String? = null, typed: Boolean = false): PlaylistFolderRows {
    val playlists = this?.items.orEmpty().filterIsInstance<AndroidLibraryItem.Playlist>()
    val tree = this?.playlistFolders
    if (tree == null || typed) return PlaylistFolderRows(null, emptyList(), if (folder == null) playlists else emptyList())
    val own = tree.folders.firstOrNull { it.id == folder }
    return PlaylistFolderRows(
        title = own?.name,
        folders = tree.folders.filter { it.parent == folder }.map { inner ->
            PlaylistFolderRows.Folder(inner.id, inner.name, playlists.count { tree.isWithin(tree.places[it.rawId], inner.id) })
        },
        playlists = playlists.filter { tree.places[it.rawId] == folder },
        isGone = folder != null && own == null,
    )
}
