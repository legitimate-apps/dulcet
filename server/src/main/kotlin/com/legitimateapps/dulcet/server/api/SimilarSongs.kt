package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext

/**
 * Songs to follow a song, an album or an artist, from this library alone: by similar artists, as Radio
 * measures them, with some by the seed's own artists between. Where that has too little, songs by the
 * artists and by others who share a genre fill up.
 */
internal fun similarSongs(ctx: ServerContext, call: Call, container: String): Reply {
    val id = call.required("id")
    val count = call.size("count", 50)
    class Seeds(val artists: Map<String, Double>, val without: Set<String>)
    val seed = ctx.db.read {
        val kind = ctx.catalog.kindOf(id) ?: throw SubsonicError.notFound()
        if (!ctx.access.canReadCatalog(call.user.id, kind, id)) throw SubsonicError.notFound()
        if (kind == "artist") return@read Seeds(mapOf(id to 1.0), emptySet())
        val tracks = "SELECT t.id FROM track t WHERE t.${if (kind == "song") "id" else "album_id"} = ? AND ${ctx.access.catalogPredicate(call.user.id, "track", "t")}"
        val artists = HashMap<String, Double>()
        // Whoever only sings along says less about the song than its artist.
        query("SELECT DISTINCT c.track_id,c.artist_id,c.artist_id=t.artist_id AS main FROM track_artist c JOIN track t ON t.id=c.track_id WHERE c.role IN ('artist','albumartist') AND c.track_id IN ($tracks)", id) {
            artists.merge(it.string("artist_id"), if (it.bool("main")) 1.0 else 0.3, Double::plus)
        }
        // The seed's album has just been heard, or its next songs come anyway.
        val album = if (kind == "song") "(SELECT album_id FROM track WHERE id = ?)" else "?"
        Seeds(artists, query("SELECT id FROM track WHERE album_id = $album", id) { it.string("id") }.toSet())
    }
    // Outside a transaction: the stations' library may have to be read first.
    val following = if (count == 0) emptyList() else ctx.radio.following(call.user.id, seed.artists, seed.without, count)
    val nodes = ctx.catalog.songsById(call.user.id, following, "song").associateBy { it["id"] as String }
    val near = following.mapNotNull(nodes::get)
    val songs = if (near.size >= count) near else near + neighbours(ctx, call, id, count).filter { it["id"] !in nodes }.take(count - near.size)
    return ok { child(container) { songs.forEach { add(it) } } }
}

/** Alternate artist matches and other artists sharing a seed genre, at random. */
private fun neighbours(ctx: ServerContext, call: Call, id: String, count: Int): List<Node> =
    // Seed resolution, metadata and candidates share one catalog/policy snapshot. In particular,
    // a visible album or artist must not inherit genres or credits from its hidden tracks.
    ctx.db.read {
        val kind = ctx.catalog.kindOf(id) ?: throw SubsonicError.notFound()
        if (!ctx.access.canReadCatalog(call.user.id, kind, id)) throw SubsonicError.notFound()
        if (count == 0) return@read emptyList<Node>()

        val seedWhere = when (kind) {
            "song" -> "t.id = ?"
            "album" -> "t.album_id = ?"
            else -> "t.id IN (SELECT track_id FROM track_artist WHERE artist_id = ? AND role IN ('artist', 'albumartist'))"
        }
        // Artist ids name exactly that artist, rather than all of their collaborators. Song and
        // album ids use all performing and album-artist credits (never composer-only credits).
        val seedArtists = if (kind == "artist") "SELECT ? AS artist_id" else """
            SELECT DISTINCT artist_id FROM track_artist
            WHERE track_id IN (SELECT id FROM seed_tracks) AND role IN ('artist', 'albumartist')
        """.trimIndent()
        val seedArgs = if (kind == "artist") listOf(id, id) else listOf(id)
        val seeds = """
            WITH seed_tracks AS (
                SELECT t.id, t.album_id FROM track t
                WHERE ($seedWhere) AND ${ctx.access.catalogPredicate(call.user.id, "track", "t")}
            ), seed_artists AS ($seedArtists), seed_genres AS (
                SELECT DISTINCT genre FROM track_genre WHERE track_id IN (SELECT id FROM seed_tracks)
            )
        """.trimIndent()
        val sameArtist = """
            EXISTS (SELECT 1 FROM track_artist credit WHERE credit.track_id = t.id
                AND credit.role IN ('artist', 'albumartist')
                AND credit.artist_id IN (SELECT artist_id FROM seed_artists))
        """.trimIndent()
        val otherAlbum = if (kind == "artist") "1=1" else "t.album_id NOT IN (SELECT album_id FROM seed_tracks)"
        val notSeed = if (kind == "artist") "1=1" else "t.id NOT IN (SELECT id FROM seed_tracks)"
        fun candidates(condition: String) = ctx.catalog.songs(
            call.user.id,
            "t.id IN ($seeds SELECT t.id FROM track t WHERE $condition)",
            seedArgs, order = "RANDOM()", limit = count,
        )
        val artist = candidates("($sameArtist) AND $otherAlbum AND $notSeed")
        val genre = candidates("""
            NOT ($sameArtist) AND $notSeed AND EXISTS (
                SELECT 1 FROM track_genre g WHERE g.track_id = t.id
                    AND g.genre COLLATE NOCASE IN (SELECT genre FROM seed_genres)
            )
        """.trimIndent())
        // The buckets are disjoint. Take enough from each to fill the request if the other runs
        // short; requests of at least two songs contain both kinds when both buckets have results.
        buildList {
            for (index in 0 until maxOf(artist.size, genre.size)) {
                artist.getOrNull(index)?.let { add(it) }
                genre.getOrNull(index)?.let { add(it) }
            }
        }.take(count)
    }

/** What is known of an artist: those held here who are most like them. An artist unlike any other here has an empty answer. */
internal fun artistInfo(ctx: ServerContext, call: Call, container: String): Reply {
    val ids = ctx.radio.similarArtists(call.user.id, call.required("id"), call.size("count", 20))
    val nodes = if (ids.isEmpty()) emptyMap() else ctx.catalog.artists(call.user.id, "ar.id IN (${ids.joinToString(",") { "?" }})", ids, elementName = "similarArtist").associateBy { it["id"] as String }
    return ok { child(container) { ids.forEach { id -> nodes[id]?.let { add(it) } } } }
}
