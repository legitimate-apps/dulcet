package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.playlists.SmartRules

/** `dulcetSmartPlaylists` (docs/dulcet-server/dulcet-smart-playlists-extension.md). Everything else about one is as with any playlist. */
fun smartPlaylistHandlers(ctx: ServerContext): Map<String, Handler> {
    val smart = ctx.smartPlaylists
    fun handler(block: (Call) -> Reply): Handler = { call -> extensionCall { block(call) } }
    /** Without its songs, which can be thousands. Whoever opens it asks for them. */
    fun answer(call: Call, id: String) = ctx.db.read { ok { put(playlistNode(playlistRows("p.id = ?", id).first(), call.user.id, ctx)) } }
    return mapOf(
        "createDulcetSmartPlaylist" to handler { c -> answer(c, smart.create(c.user.id, c.required("key"), c.required("name"), SmartRules.read(c.required("rules")))) },
        "updateDulcetSmartPlaylist" to handler { c ->
            val id = c.required("playlistId")
            smart.change(c.user.id, id, c.param("name"), SmartRules.read(c.required("rules"))); answer(c, id)
        },
        "getDulcetSmartPlaylist" to handler { c ->
            val rules = smart.rules(c.user.id, c.required("playlistId"))
            ok { child("dulcetSmartPlaylist") { this["rules"] = rules.toString() } }
        },
        "previewDulcetSmartPlaylist" to handler { c ->
            val now = smart.preview(c.user.id, SmartRules.read(c.required("rules")), c.param("playlistId"))
            ok { child("dulcetSmartPlaylist") { this["songCount"] = now.songs; this["duration"] = now.seconds; strings("covers", now.covers) } }
        },
    )
}
