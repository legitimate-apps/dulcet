package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.Ids
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.api.libraryShows
import com.legitimateapps.dulcet.server.api.librarySongs
import com.legitimateapps.dulcet.server.auth.PlaylistAction
import com.legitimateapps.dulcet.server.auth.PlaylistAnswer
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.isLossless
import com.legitimateapps.dulcet.server.media.RequestFiles
import com.legitimateapps.dulcet.server.v1.*
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

/**
 * Playlists that fill themselves by [SmartRules]. Each is a playlist like any other, with its rules beside it in a table
 * of their own, so every app plays it and the server before this one shows the songs it held last. Nobody changes those
 * songs by hand. Whatever can change them marks the playlist in `api_playlist_due`, and a thread works it out again a
 * little later, once for all that came together: the plays a phone kept while it was offline, or an album added.
 * Choosing reads the whole library, a second or two of it, so it is never part of a write: everybody's hearts wait for one.
 */
class SmartPlaylists(private val ctx: ServerContext) : AutoCloseable {
    private val db = ctx.db
    private val log = LoggerFactory.getLogger(javaClass)
    private val working = Any()
    @Volatile private var closed = false

    class Preview(val songs: Int, val seconds: Long, val covers: List<String>)

    fun start() {
        Thread({
            while (!closed) {
                runCatching { Thread.sleep(LOOK); work() }.onFailure { if (!closed) log.warn("Smart playlists wait: {}", it.plain()) }
            }
        }, "smart-playlists").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    override fun close() { closed = true }

    /** Works out what is due. While a scan writes it leaves the database alone, and what is due waits. */
    internal fun work(now: Long = System.currentTimeMillis()) {
        val ids = db.read {
            query("SELECT playlist_id FROM api_playlist_due WHERE at<=? UNION SELECT playlist_id FROM api_playlist_rules WHERE live=1 AND next_at<=?", now, now) { it.string("playlist_id") }
        }
        for (id in ids) {
            if (closed || ctx.scanner.isScanning) return
            runCatching { renew(id) }.onFailure { log.warn("A smart playlist stays as it is for now: {}", it.plain()) }
        }
    }

    /** For somebody who opens it: what they did a moment ago is in it. */
    fun bringUpToDate(id: String) {
        if (db.read { long("SELECT COUNT(*) FROM api_playlist_due WHERE playlist_id=?", id) } == 0L || ctx.scanner.isScanning) return
        fun now() { runCatching { renew(id) }.onFailure { log.warn("A smart playlist is shown as it was: {}", it.plain()) } }
        RequestFiles.current?.aside("renew" to id, ::now) ?: now()
    }

    /** One that is there already stays as it is: the answer to making it was lost. Whoever makes it chooses [key]. */
    internal fun create(userId: String, key: String, name: String, rules: SmartRules): String {
        val id = Ids.of("playlist", userId, "smart", key)
        if (db.read { exists(id) }) return id
        val songs = chosen(userId, rules, null).map { it.id }
        db.write {
            if (exists(id)) return@write
            val now = System.currentTimeMillis()
            execute("INSERT INTO playlist(id,owner_id,name,comment,public,created,changed) VALUES (?,?,?,?,?,?,?)", id, userId, named(name), "", false, now, now)
            store(id, userId, rules)
            savePlaylistEntries(id, songs.map { PlaylistEntry.new(it, null, now) })
        }
        return id
    }

    internal fun change(userId: String, id: String, name: String?, rules: SmartRules) {
        requireOwner(userId, id)
        val songs = chosen(userId, rules, id).map { it.id }
        db.write {
            requireOwner(userId, id)
            if (isMadeFrom(rules.playlists, id)) throw ApiProblem(409, "conflict", "A playlist can't be made from itself")
            store(id, userId, rules)
            fill(id, songs)
            execute("UPDATE playlist SET name=COALESCE(?,name),changed=? WHERE id=?", name?.let(::named), System.currentTimeMillis(), id)
        }
    }

    /** The rules of [id], for the one who made them: they can name things that nobody else knows of. */
    fun rules(userId: String, id: String): JsonObject {
        requireOwner(userId, id)
        return ownRules(id) ?: throw ApiProblem(404, "not-found")
    }

    /** The same for a caller that has made sure whose they are. */
    internal fun ownRules(id: String): JsonObject? = db.read { string("SELECT rules FROM api_playlist_rules WHERE playlist_id=?", id) }?.let { Json.parseToJsonElement(it).jsonObject }

    /** What [rules] would hold now, in place of what [id] holds. */
    internal fun preview(userId: String, rules: SmartRules, id: String?): Preview {
        val songs = chosen(userId, rules, id)
        return Preview(songs.size, songs.sumOf { it.seconds.toLong() }, ctx.playlistPictures.covers(songs.map { it.id }))
    }

    fun isSmart(id: String): Boolean = db.read { long("SELECT COUNT(*) FROM api_playlist_rules WHERE playlist_id=?", id) } > 0

    fun mayEditRules(userId: String, id: String): Boolean = db.read { isOwner(userId, id) } && ctx.access.playlists.may(userId, id, PlaylistAction.ChangeDetails)

    private fun requireOwner(userId: String, id: String) {
        if (mayEditRules(userId, id)) return
        throw if (ctx.access.playlists.answer(userId, id, PlaylistAction.Read) == PlaylistAnswer.Unknown || !isSmart(id)) ApiProblem(404, "not-found") else ApiProblem(403, "permission-denied")
    }

    private fun Db.Session.isOwner(userId: String, id: String) = long("SELECT COUNT(*) FROM api_playlist_rules WHERE playlist_id=? AND owner_id=?", id, userId) > 0
    private fun Db.Session.exists(id: String) = long("SELECT COUNT(*) FROM playlist WHERE id=?", id) > 0

    private fun Db.Session.store(id: String, userId: String, rules: SmartRules) {
        execute("INSERT OR REPLACE INTO api_playlist_rules(playlist_id,owner_id,rules,live,hangs_on,next_at) VALUES (?,?,?,?,?,?)", id, userId, rules.json.toString(), rules.live, rules.hangsOn.sumOf { it.bit }, next(rules))
        execute("DELETE FROM api_playlist_rules_source WHERE playlist_id=?", id)
        batch("INSERT INTO api_playlist_rules_source(playlist_id,source_id) VALUES (?,?)", rules.playlists.map { listOf(id, it) })
        execute("DELETE FROM api_playlist_due WHERE playlist_id=?", id)
    }

    /** Songs drop out of "in the last 2 weeks" by themselves. Once a day everything is looked at, whatever was missed. */
    private fun next(rules: SmartRules) = System.currentTimeMillis() + if (SmartRules.Cause.Time in rules.hangsOn) TimeUnit.HOURS.toMillis(1) else TimeUnit.DAYS.toMillis(1)

    /** For a request: it may be one transaction, and the songs are chosen before that. */
    private fun chosen(userId: String, rules: SmartRules, id: String?): List<SmartSong> {
        fun now(): List<SmartSong> {
            check(!db.heldByCurrentThread()) { "Nobody who writes waits for this" }
            return db.read { choose(userId, rules, if (id != null && isOwner(userId, id)) currentEntries(id).map { it.track } else emptyList()) }
        }
        return RequestFiles.current?.aside(Triple(userId, id, rules.json), ::now) ?: now()
    }

    private fun renew(id: String) = synchronized(working) {
        // The mark goes first. Whatever happens from here on makes a new one, and after a failure it is tried again.
        val (owner, text) = db.write {
            execute("DELETE FROM api_playlist_due WHERE playlist_id=?", id)
            execute("UPDATE api_playlist_rules SET next_at=? WHERE playlist_id=?", System.currentTimeMillis() + RETRY, id)
            single("SELECT owner_id,rules FROM api_playlist_rules WHERE playlist_id=? AND live=1", id) { it.string("owner_id") to it.string("rules") }
        } ?: return@synchronized
        val rules = SmartRules.read(text)
        val songs = db.read { choose(owner, rules, currentEntries(id).map { it.track }) }.map { it.id }
        db.write {
            if (string("SELECT rules FROM api_playlist_rules WHERE playlist_id=?", id) != text) return@write
            fill(id, songs)
            execute("UPDATE api_playlist_rules SET next_at=? WHERE playlist_id=?", next(rules), id)
        }
    }

    /** Nothing is written, and no device told, when the songs are the same. */
    private fun Db.Session.fill(id: String, songs: List<String>) {
        val old = playlistEntries(id)
        if (old.map { it.track } != songs) savePlaylistEntries(id, matchEntries(old, songs) { PlaylistEntry.new(it, null) })
    }

    private fun Db.Session.isMadeFrom(sources: Set<String>, id: String): Boolean {
        val seen = HashSet<String>(); val left = ArrayDeque(sources)
        while (left.isNotEmpty()) {
            val source = left.removeFirst()
            if (source == id) return true
            if (seen.add(source)) left += query("SELECT source_id FROM api_playlist_rules_source WHERE playlist_id=?", source) { it.string("source_id") }
        }
        return false
    }

    private fun Db.Session.choose(userId: String, rules: SmartRules, current: List<String>): List<SmartSong> {
        // Whoever has everything in their library has no times of their own for it.
        val library = if (rules.fromLibrary && libraryShows(userId) == "added") librarySongs(ctx.access, userId).associate { it.id to it.added } else null
        val albums = HashMap<String, Long>()
        query("SELECT id FROM album ORDER BY artist_order,year,name_order,id") { albums[it.string("id")] = albums.size.toLong() }
        val songs = query(
            """SELECT t.id,t.title,t.album,t.album_id,t.codec,t.suffix,t.comment,t.year,t.duration,t.bitrate,t.sample_rate,t.track_no,t.disc_no,t.bpm,t.size,t.created,t.compilation,
                n.play_count,n.rating,n.starred,n.played FROM track t LEFT JOIN annotation n ON n.user_id=? AND n.item_type='song' AND n.item_id=t.id
                WHERE ${if (library == null) "" else "t.id IN (SELECT value FROM json_each(?)) AND "}${ctx.access.catalogPredicate(userId, "track", "t")}""",
            *listOfNotNull(userId, library?.keys?.let { json(it).toString() }).toTypedArray(),
        ) {
            val id = it.string("id"); val codec = it.stringOrNull("codec"); val disc = it.intOrNull("disc_no"); val track = it.intOrNull("track_no")
            SmartSong(
                id, it.string("title"), it.string("album"), SmartRules.kind(codec, it.string("suffix")), it.stringOrNull("comment"),
                it.intOrNull("year"), it.double("duration").toInt(), it.int("bitrate"), it.intOrNull("sample_rate"), track, disc, it.intOrNull("bpm"), it.long("size"),
                it.int("play_count"), it.int("rating"), it.longOrNull("starred") != null, it.longOrNull("played")?.takeIf { at -> at > 0 },
                library?.get(id) ?: it.long("created"), it.bool("compilation"), isLossless(codec),
                place = ((albums[it.string("album_id")] ?: 0L) shl 32) or ((disc ?: 0).coerceIn(0, 0x7FFF).toLong() shl 16) or (track ?: 0).coerceIn(0, 0xFFFF).toLong(),
            )
        }
        return rules.choose(songs, Facts(this, userId), current)
    }

    private inner class Facts(private val session: Db.Session, private val userId: String) : SmartFacts {
        private val credits = HashMap<String, Map<String, List<String>>>()
        override fun credits(role: String) = credits.getOrPut(role) {
            val written = when (role) { "artist" -> " UNION SELECT id,artist FROM track"; "albumartist" -> " UNION SELECT id,album_artist FROM track"; else -> "" }
            lists("SELECT track_id AS id,name AS value FROM track_artist WHERE role=?$written", role)
        }
        override val genres by lazy { lists("SELECT track_id AS id,genre AS value FROM track_genre") }
        override val atmos by lazy { session.query("SELECT track_id FROM atmos_track") { it.string("track_id") }.toSet() }
        override val listeners by lazy { session.query("SELECT track_id,listeners FROM track_popularity") { it.string("track_id") to it.int("listeners") }.toMap() }
        override fun playlist(id: String): Set<String>? =
            if (!ctx.access.playlists.may(userId, id, PlaylistAction.Read)) null else session.query("SELECT track_id FROM playlist_track WHERE playlist_id=?", id) { it.string("track_id") }.toSet()

        private fun lists(sql: String, vararg args: Any?): Map<String, List<String>> = HashMap<String, MutableList<String>>().also { all ->
            session.query(sql, *args) { all.getOrPut(it.string("id")) { ArrayList(2) }.add(it.string("value")) }
        }
    }

    private fun named(name: String) = name.trim().also { if (it.isEmpty() || it.length > LONGEST_NAME) throw ApiProblem(400, "invalid-request", "A name has 1 to $LONGEST_NAME characters") }

    companion object {
        private const val LONGEST_NAME = 200
        private const val LOOK = 5_000L
        private val RETRY = TimeUnit.MINUTES.toMillis(10)
        /** In seconds. Plays are gathered for a minute, and what somebody does by hand they want to see. */
        private const val AFTER_PLAYS = 60
        private const val SOON = 3

        /** Marks the playlists [which] of `api_playlist_rules r`. A mark that is there keeps its time. */
        private fun due(which: String, seconds: Int) = "INSERT INTO api_playlist_due(playlist_id,at) SELECT r.playlist_id,CAST((julianday('now')-2440587.5)*86400000 AS INTEGER)+${seconds * 1000} FROM api_playlist_rules r WHERE $which " +
            "ON CONFLICT(playlist_id) DO UPDATE SET at=MIN(at,excluded.at)"

        /** Tables of their own and what marks a playlist. Older versions of the server ignore the first and keep up the second. */
        internal fun install(session: Db.Session) = with(session) {
            execute("""CREATE TABLE IF NOT EXISTS api_playlist_rules(playlist_id TEXT PRIMARY KEY REFERENCES playlist(id) ON DELETE CASCADE,owner_id TEXT NOT NULL,rules TEXT NOT NULL,
                live INTEGER NOT NULL,hangs_on INTEGER NOT NULL,next_at INTEGER NOT NULL) WITHOUT ROWID""")
            execute("CREATE INDEX IF NOT EXISTS api_playlist_rules_owner ON api_playlist_rules(owner_id)")
            execute("CREATE TABLE IF NOT EXISTS api_playlist_rules_source(playlist_id TEXT NOT NULL REFERENCES playlist(id) ON DELETE CASCADE,source_id TEXT NOT NULL,PRIMARY KEY(playlist_id,source_id)) WITHOUT ROWID")
            execute("CREATE INDEX IF NOT EXISTS api_playlist_rules_source_of ON api_playlist_rules_source(source_id)")
            execute(com.legitimateapps.dulcet.server.db.Schema.USER_ACCESS)
            execute("CREATE TABLE IF NOT EXISTS api_playlist_due(playlist_id TEXT PRIMARY KEY REFERENCES playlist(id) ON DELETE CASCADE,at INTEGER NOT NULL) WITHOUT ROWID")
            fun mark(name: String, event: String, condition: String, which: String, seconds: Int) =
                execute("CREATE TRIGGER IF NOT EXISTS api_playlist_due_$name AFTER $event WHEN $condition BEGIN ${due("r.live=1 AND $which", seconds)}; END")
            fun theirs(row: String, vararg causes: SmartRules.Cause) = "r.owner_id=$row.user_id AND r.hangs_on&${causes.sumOf { it.bit }}"
            mark("played", "UPDATE OF play_count,played ON annotation", "NEW.item_type='song' AND (OLD.play_count<>NEW.play_count OR OLD.played IS NOT NEW.played)", theirs("NEW", SmartRules.Cause.Plays), AFTER_PLAYS)
            mark("favorite", "UPDATE OF starred ON annotation", "NEW.item_type='song' AND (OLD.starred IS NULL)<>(NEW.starred IS NULL)", theirs("NEW", SmartRules.Cause.Favorites), SOON)
            mark("rated", "UPDATE OF rating ON annotation", "NEW.item_type='song' AND OLD.rating<>NEW.rating", theirs("NEW", SmartRules.Cause.Ratings), SOON)
            mark("moved", "INSERT ON annotation", "NEW.item_type='song' AND (NEW.play_count>0 OR NEW.starred IS NOT NULL OR NEW.rating>0)", theirs("NEW", SmartRules.Cause.Plays, SmartRules.Cause.Favorites, SmartRules.Cause.Ratings), AFTER_PLAYS)
            mark("added", "INSERT ON library_item", "NEW.item_type IN ('song','album')", theirs("NEW", SmartRules.Cause.Library), SOON)
            mark("removed", "DELETE ON library_item", "OLD.item_type IN ('song','album')", theirs("OLD", SmartRules.Cause.Library), SOON)
            // Whatever changes songs leaves another stamp: a scan, or a pass that puts something right in them.
            mark("catalog", "UPDATE OF value ON meta", "NEW.key='discover_scan_stamp' AND OLD.value<>NEW.value", "1", SOON)
            mark("catalog_first", "INSERT ON meta", "NEW.key='discover_scan_stamp'", "1", SOON)
            // Folders a person may hear: any live smart playlist of theirs can gain or lose songs.
            mark("folders_set", "INSERT ON api_user_access", "NEW.source_ids IS NOT NULL", "r.owner_id=NEW.user_id", SOON)
            mark("folders", "UPDATE OF source_ids ON api_user_access", "OLD.source_ids IS NOT NEW.source_ids", "r.owner_id=NEW.user_id", SOON)
            mark("folders_cleared", "DELETE ON api_user_access", "OLD.source_ids IS NOT NULL", "r.owner_id=OLD.user_id", SOON)
            // Other songs in a playlist that rules name, and whether their owner may still read it.
            fun from(id: String) = "r.playlist_id IN (SELECT playlist_id FROM api_playlist_rules_source WHERE source_id=$id)"
            mark("source", "UPDATE OF changed,public ON playlist", "1", from("NEW.id"), SOON)
            mark("source_gone", "DELETE ON playlist", "1", from("OLD.id"), SOON)
            mark("source_shared", "INSERT ON playlist_member", "1", from("NEW.playlist_id"), SOON)
            mark("source_left", "DELETE ON playlist_member", "1", from("OLD.playlist_id"), SOON)
        }
    }
}
