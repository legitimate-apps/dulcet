package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.playlists.PlaylistFolder

/** `dulcetPlaylistFolders` (docs/dulcet-server/dulcet-playlist-folders-extension.md). `getPlaylists` says what there is. */
fun playlistFolderHandlers(ctx: ServerContext): Map<String, Handler> {
    val folders = ctx.playlistFolders
    fun handler(block: (Call) -> Reply): Handler = { call -> extensionCall { block(call) } }
    fun answer(folder: PlaylistFolder) = ok { child("dulcetPlaylistFolder") { describe(folder) } }
    return mapOf(
        "createDulcetPlaylistFolder" to handler { c -> answer(folders.create(c.user.id, c.required("id"), c.required("name"), c.param("parent"))) },
        "updateDulcetPlaylistFolder" to handler { c -> answer(folders.change(c.user.id, c.required("id"), c.param("name"), c.param("parent"))) },
        "deleteDulcetPlaylistFolder" to handler { c -> folders.delete(c.user.id, c.required("id")); ok() },
        "moveDulcetPlaylists" to handler { c -> folders.move(c.user.id, c.params("playlistId"), c.param("folder")?.ifEmpty { null }); ok() },
    )
}

internal fun Node.describe(folder: PlaylistFolder) {
    this["id"] = folder.id
    this["name"] = folder.name
    folder.parent?.let { this["parent"] = it }
}
