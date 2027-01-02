package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext

internal val Call.isDownload: Boolean
    get() = method == "download" || method == "stream" && bool("dulcetDownload", false)

/** Apply the same live account policy to legacy calls before binary or catalog handlers run. */
internal fun authorizeRest(ctx: ServerContext, call: Call) {
    if(call.isDownload && !ctx.access.download(call.user.id)) throw SubsonicError.notAuthorized()
    if(call.method in setOf("getShares", "createShare", "updateShare", "deleteShare") && !ctx.access.share(call.user.id)) throw SubsonicError.notAuthorized()
    fun requireVisible(type: String, id: String) {
        if(ctx.access.canReadCatalog(call.user.id,type,id)) return
        // An album whose files another release replaced has a new id. Not answered with that album itself: the caller asked for this id.
        val next = if(type == "album") ctx.apiCatalog.liveReplacements(type,listOf(id)).singleOrNull()?.takeIf { it != id && ctx.access.canReadCatalog(call.user.id,type,it) } else null
        throw if(next == null) SubsonicError.notFound() else SubsonicError(70,"Album not found",replacedBy=next)
    }
    // A song from a streaming service is no track: its id is good for the person it was found for, to play and to look at, never to download.
    call.param(if(call.method == "getTranscodeDecision") "mediaId" else "id")?.takeIf(ctx.serviceSongs::isId)?.let { id ->
        if(call.isDownload) throw SubsonicError.notFound("Song")
        if(call.method in setOf("getSong", "stream", "getCoverArt", "getTranscodeDecision", "getLyricsBySongId")) { ctx.serviceSongs.find(call.user.id, id) ?: throw SubsonicError.notFound("Song"); return }
    }
    if(call.method == "getCoverArt" && call.param("id")?.let(com.legitimateapps.dulcet.server.streaming.ServiceKind::isSymbol) == true) return
    if(call.method == "getCoverArt" && call.param("id")?.let { ctx.serviceSongs.isShown(call.user.id, it) } == true) return
    when(call.method) {
        "getSong", "stream", "download", "getLyricsBySongId" -> call.param("id")?.let { requireVisible("track",it) }
        "getAlbum", "getAlbumInfo", "getAlbumInfo2" -> call.param("id")?.let { requireVisible("album",it) }
        "getArtist", "getArtistInfo", "getArtistInfo2" -> call.param("id")?.let { requireVisible("artist",it) }
        "getMusicDirectory" -> call.param("id")?.let { requireVisible(ctx.catalog.kindOf(it) ?: throw SubsonicError.notFound(),it) }
        "getTranscodeDecision", "getTranscodeStream" -> call.param("mediaId")?.let { requireVisible("track",it) }
        "getCoverArt" -> call.param("id")?.let { if(!ctx.access.canReadArtwork(call.user,it)) throw SubsonicError.notFound("Artwork") }
    }
}
