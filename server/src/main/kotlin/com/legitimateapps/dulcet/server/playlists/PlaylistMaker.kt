package com.legitimateapps.dulcet.server.playlists

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.PlaylistAction
import com.legitimateapps.dulcet.server.auth.User
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.playlists.PlaylistLibrary.Song
import com.legitimateapps.dulcet.server.v1.*
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneId
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.slf4j.LoggerFactory

/**
 * Playlists made on request by a model that runs outside this server. The server keeps the requests, says what goes with
 * them, answers what the model looks up, checks the list and puts it in place; a worker with its own token fetches one job
 * at a time and runs whatever model it likes. A request ([Recipe]) is an outline until its playlist is made, and goes with
 * that playlist. Everything here lives in tables of its own, which a server without this part ignores.
 */
class PlaylistMaker(private val ctx: ServerContext, private val clock: () -> Long = System::currentTimeMillis) : AutoCloseable {
    private val db = ctx.db
    private val log = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        db.write {
            execute("CREATE TABLE IF NOT EXISTS api_playlist_taste(user_id TEXT PRIMARY KEY REFERENCES user(id) ON DELETE CASCADE,about TEXT NOT NULL DEFAULT '',never TEXT NOT NULL DEFAULT '[]',zone TEXT)")
            execute("CREATE TABLE IF NOT EXISTS api_playlist_elsewhere(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,source TEXT NOT NULL,artist TEXT NOT NULL,title TEXT NOT NULL,plays INTEGER NOT NULL,last INTEGER,added INTEGER,favorite INTEGER NOT NULL,PRIMARY KEY(user_id,source,artist,title)) WITHOUT ROWID")
            execute("CREATE TABLE IF NOT EXISTS api_playlist_maker(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,worker TEXT NOT NULL,id TEXT NOT NULL,name TEXT NOT NULL,place INTEGER NOT NULL,seen INTEGER NOT NULL,PRIMARY KEY(user_id,worker,id)) WITHOUT ROWID")
            execute("""CREATE TABLE IF NOT EXISTS api_playlist_recipe(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,id TEXT NOT NULL,origin TEXT NOT NULL,title TEXT,request TEXT NOT NULL,seeds TEXT NOT NULL,because TEXT,maker TEXT,questions TEXT,
                playlist_id TEXT UNIQUE REFERENCES playlist(id) ON DELETE CASCADE,made TEXT,previous TEXT,removed TEXT NOT NULL DEFAULT '[]',new_songs INTEGER NOT NULL DEFAULT 0,created INTEGER NOT NULL,expires INTEGER,passed INTEGER,PRIMARY KEY(user_id,id))""")
            execute("""CREATE TABLE IF NOT EXISTS api_playlist_job(id TEXT PRIMARY KEY,user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,recipe_id TEXT,kind TEXT NOT NULL,state TEXT NOT NULL,problem TEXT,maker TEXT,attempts INTEGER NOT NULL DEFAULT 0,created INTEGER NOT NULL,started INTEGER,finished INTEGER,
                FOREIGN KEY(user_id,recipe_id) REFERENCES api_playlist_recipe(user_id,id) ON DELETE CASCADE)""")
            execute("CREATE INDEX IF NOT EXISTS api_playlist_job_recipe ON api_playlist_job(user_id,recipe_id,created)")
            // What a model was started for in the last day. A job goes with its playlist; what it cost doesn't.
            execute("CREATE TABLE IF NOT EXISTS api_playlist_run(user_id TEXT NOT NULL REFERENCES user(id) ON DELETE CASCADE,at INTEGER NOT NULL)")
        }
    }
    /** For a server that serves, not for a command on the command line beside one that does. */
    fun start() {
        // What a job was given lives in memory, so nobody can go on with one from before a restart.
        db.write { execute("UPDATE api_playlist_job SET state='waiting' WHERE state='working'") }
        scope.launch { while (isActive) { delay(LOOK_EVERY); runCatching { tidy() }.onFailure { log.warn("Looking after playlist jobs failed: {}", it.plain()) } } }
    }
    override fun close() { scope.cancel() }

    // ---- what is stored ----------------------------------------------------------------------------------------

    /** One state of a made playlist: enough to put it back, and to tell what its owner changed by hand. [title] and [description] are what its maker called it, whatever they call it. */
    private class Version(val title: String, val description: String, val request: String, val at: Long, val songs: List<Line>, val missing: JsonArray) {
        class Line(val entry: String, val track: String, val note: String, /** Put in by the owner, so it stays until they take it out. */ val mine: Boolean, /** Who had added it, for a list that is put back. */ val by: String? = null)
        fun json() = j("title" to title, "description" to description, "request" to request, "at" to at, "songs" to songs.map { j("entry" to it.entry, "track" to it.track, "note" to it.note, "mine" to it.mine, "by" to it.by) }, "missing" to missing)
        companion object {
            fun of(text: String?): Version? = text?.let { Json.parseToJsonElement(it).jsonObject }?.let { v ->
                fun said(name: String) = v.getValue(name).jsonPrimitive.content
                Version(said("title"), said("description"), said("request"), v.getValue("at").jsonPrimitive.long, v.getValue("songs").jsonArray.map { it.jsonObject }.map { Line(it.getValue("entry").jsonPrimitive.content, it.getValue("track").jsonPrimitive.content, it.getValue("note").jsonPrimitive.content, it.getValue("mine").jsonPrimitive.boolean, it["by"]?.jsonPrimitive?.contentOrNull) }, v.getValue("missing").jsonArray)
            }
        }
    }
    private class Recipe(val id: String, val origin: String, val title: String?, val request: String, val seeds: List<PlaylistSeed>, val because: String?, val maker: String?, val questions: String?, val playlist: String?, val made: Version?, val previous: Version?, val removed: Set<String>, val newSongs: Int, val created: Long, val expires: Long?, val passed: Long?) {
        fun with(change: Change) = Recipe(id, origin, change.title ?: title, change.request ?: request, change.seeds ?: seeds, because, change.maker ?: maker, questions, playlist, made, previous, removed, newSongs, created, expires, passed)
    }
    private class Job(val id: String, val user: String, val recipe: String?, val kind: String, val state: String, val problem: String?, val maker: String?, val attempts: Int, val created: Long, val started: Long?, val finished: Long?)
    private fun recipe(row: Db.Row) = Recipe(row.string("id"), row.string("origin"), row.stringOrNull("title"), row.string("request"), seeds(Json.parseToJsonElement(row.string("seeds"))), row.stringOrNull("because"), row.stringOrNull("maker"), row.stringOrNull("questions"), row.stringOrNull("playlist_id"),
        Version.of(row.stringOrNull("made")), Version.of(row.stringOrNull("previous")), Json.parseToJsonElement(row.string("removed")).jsonArray.map { it.jsonPrimitive.content }.toSet(), row.int("new_songs"), row.long("created"), row.longOrNull("expires"), row.longOrNull("passed"))
    private fun job(row: Db.Row) = Job(row.string("id"), row.string("user_id"), row.stringOrNull("recipe_id"), row.string("kind"), row.string("state"), row.stringOrNull("problem"), row.stringOrNull("maker"), row.int("attempts"), row.long("created"), row.longOrNull("started"), row.longOrNull("finished"))
    private fun Db.Session.recipe(user: String, id: String): Recipe? = single("SELECT * FROM api_playlist_recipe WHERE user_id=? AND id=?", user, id, map = ::recipe)
    /** The newest job of a request, which says what is going on with it. */
    private fun Db.Session.latest(user: String, recipe: String): Job? = single("SELECT * FROM api_playlist_job WHERE user_id=? AND recipe_id=? ORDER BY created DESC,rowid DESC LIMIT 1", user, recipe, map = ::job)

    // ---- what the app reads ------------------------------------------------------------------------------------

    /** Outlines that suit now, newest first, and every request with a playlist or a job. The last ideas stay until there are new ones. */
    fun list(user: User): List<JsonObject> = db.read {
        val all = query("SELECT * FROM api_playlist_recipe WHERE user_id=? AND passed IS NULL ORDER BY created DESC,id", user.id, map = ::recipe).map { it to latest(user.id, it.id) }
        val (outlines, rest) = all.partition { (recipe, job) -> recipe.origin == SUGGESTED && recipe.playlist == null && job?.state !in ACTIVE }
        val last = outlines.firstOrNull()?.first?.created ?: 0
        (outlines.filter { (recipe) -> (recipe.expires ?: Long.MAX_VALUE) > clock() || recipe.created > last - MINUTE }.take(MOST_OUTLINES) + rest).map { (recipe, job) -> json(user, recipe, job) }
    }
    fun get(user: User, id: String): JsonObject = db.read {
        val recipe = recipe(user.id, id) ?: outline(user, id) ?: throw ApiProblem(404, "not-found")
        val made = recipe.made; val now = recipe.playlist?.let { ctx.apiUserData.lines(it) }.orEmpty()
        val notes = made?.songs.orEmpty().filter { it.note.isNotEmpty() }.let { lines -> now.mapNotNull { (entry, track) -> (lines.firstOrNull { it.entry == entry } ?: lines.firstOrNull { it.track == track })?.let { j("entryId" to entry, "trackId" to track, "note" to it.note) } } }
        JsonObject(json(user, recipe, latest(user.id, id)) + j("notes" to notes, "missing" to (made?.missing ?: JsonArray(emptyList()))))
    }
    private fun Db.Session.json(user: User, recipe: Recipe, job: Job?): JsonObject {
        val state = if (job?.state in ACTIVE) job!!.state else if (recipe.playlist != null) "made" else if (job?.state == "failed") "failed" else "open"
        val going = job?.let { sessions[it.id] }
        return j("id" to recipe.id, "type" to "playlistRecipe", "origin" to recipe.origin, "title" to (recipe.playlist?.let { string("SELECT name FROM playlist WHERE id=?", it) } ?: recipe.title), "request" to recipe.request, "seeds" to recipe.seeds.map { j("type" to it.type, "id" to it.id) }, "because" to recipe.because, "maker" to recipe.maker, "state" to state,
            "kind" to job?.kind.takeIf { state in ACTIVE }, "progress" to if (state == "working") progress(going, job!!) else null, "problem" to job?.problem?.takeIf { state !in ACTIVE }, "questions" to recipe.questions?.let(Json::parseToJsonElement),
            "playlistId" to recipe.playlist, "madeAt" to recipe.made?.let { iso(it.at) }, "newSongs" to recipe.newSongs, "canUndo" to (recipe.previous != null && recipe.playlist != null && ctx.apiUserData.lines(recipe.playlist).map { it.second } == recipe.made?.songs?.map { it.track }),
            "createdAt" to iso(recipe.created), "expiresAt" to if (state == "open") recipe.expires?.takeIf { it > clock() }?.let(::iso) else null)
    }
    /** What a request can be pictured with, as `coverArt` ids: the albums of its playlist or, while that is being made, of the songs looked at last, and before that what it starts from. */
    fun covers(user: User, recipe: JsonObject): List<String> = db.read {
        val visible = ctx.access.catalogPredicate(user.id, "track", "t")
        fun albums(tracks: List<String>) = tracks.mapNotNull { string("SELECT t.album_id FROM track t WHERE t.id=? AND $visible", it) }.map { "al-$it" }
        val looked = ((recipe["progress"] as? JsonObject)?.get("trackIds") as? JsonArray).orEmpty().map { it.jsonPrimitive.content }.asReversed()
        val songs = looked.ifEmpty { (recipe["playlistId"] as? JsonPrimitive)?.contentOrNull?.let { id -> ctx.apiUserData.lines(id).take(16).map { it.second } }.orEmpty() }
        val seeds = seeds(recipe["seeds"] ?: JsonArray(emptyList())).groupBy({ it.type }, { it.id })
        albums(songs).ifEmpty {
            albums(seeds["track"].orEmpty()) +
                seeds["album"].orEmpty().filter { ctx.access.canReadCatalog(user.id, "album", it) }.map { "al-$it" } +
                seeds["artist"].orEmpty().filter { ctx.access.canReadCatalog(user.id, "artist", it) }.map { "ar-$it" } +
                seeds["playlist"].orEmpty().filter { ctx.access.playlists.may(user.id, it, PlaylistAction.Read) }.map { "pl-$it" }
        }.distinct().take(8)
    }
    private fun progress(going: Session?, job: Job) = j("startedAt" to iso(job.started ?: job.created), "step" to (going?.tools?.step ?: j("kind" to "thinking")), "considered" to (going?.tools?.seen?.size ?: 0), "trackIds" to going?.tools?.seen.orEmpty().takeLast(30).map { it.track })

    /** The outline on an artist's own page needs no model: it is there for everyone with enough songs, and stored once it is used. */
    private fun Db.Session.outline(user: User, id: String): Recipe? {
        val artist = id.removePrefix(ARTIST).takeIf { it != id && it.isNotEmpty() } ?: return null
        if (!ctx.access.canReadCatalog(user.id, "artist", artist)) return null
        val name = string("SELECT name FROM artist WHERE id=?", artist) ?: return null
        val songs = long("SELECT COUNT(DISTINCT t.title) FROM track_artist a JOIN track t ON t.id=a.track_id WHERE a.artist_id=? AND a.role='artist' AND ${ctx.access.catalogPredicate(user.id, "track", "t")}", artist)
        if (songs < ENOUGH_SONGS) return null
        return Recipe(id, "artist", "$name Essentials", PlaylistPrompts.essentials(name), listOf(PlaylistSeed("artist", artist)), null, null, null, null, null, null, emptySet(), 0, clock(), null, null)
    }

    // ---- what the app does -------------------------------------------------------------------------------------

    class Change(val title: String?, val request: String?, val seeds: List<PlaylistSeed>?, val maker: String?)

    private fun asked(change: Change, id: String = UUID.randomUUID().toString()) = Recipe(id, "asked", change.title, change.request ?: throw ApiProblem(400, "invalid-request", "request is required"), change.seeds.orEmpty(), null, change.maker, null, null, null, null, emptySet(), 0, clock(), null, null)
    fun create(user: User, change: Change): JsonObject = db.write { asked(change).let { store(user, it); get(user, it.id) } }
    fun change(user: User, id: String, change: Change): JsonObject = db.write {
        if (latest(user.id, id)?.state in ACTIVE) throw ApiProblem(409, "conflict", "This playlist is being made")
        edit(user, id, change); get(user, id)
    }
    private fun Db.Session.edit(user: User, id: String, change: Change, mayBeNew: Boolean = false): Recipe {
        val new = mayBeNew && change.request != null && runCatching { UUID.fromString(id).toString() }.getOrNull() == id
        val now = recipe(user.id, id) ?: (outline(user, id) ?: if (new) asked(change, id) else null)?.also { store(user, it) } ?: throw ApiProblem(404, "not-found")
        execute("UPDATE api_playlist_recipe SET title=?,request=?,seeds=?,maker=?,passed=NULL WHERE user_id=? AND id=?", change.title ?: now.title, change.request ?: now.request, (change.seeds ?: now.seeds).let(::written), change.maker ?: now.maker, user.id, id)
        return recipe(user.id, id)!!
    }
    private fun Db.Session.store(user: User, recipe: Recipe) {
        if (long("SELECT COUNT(*) FROM api_playlist_recipe WHERE user_id=? AND origin<>'$SUGGESTED' AND playlist_id IS NULL", user.id) >= MOST_REQUESTS) throw ApiProblem(409, "conflict", "Too many requests without a playlist")
        execute("INSERT INTO api_playlist_recipe(user_id,id,origin,title,request,seeds,because,maker,created,expires) VALUES(?,?,?,?,?,?,?,?,?,?)", user.id, recipe.id, recipe.origin, recipe.title, recipe.request, written(recipe.seeds), recipe.because, recipe.maker, recipe.created, recipe.expires)
    }
    /** An outline they don't want goes and isn't suggested again; a request with a playlist stays with it. */
    fun pass(user: User, id: String) = db.write {
        val recipe = recipe(user.id, id) ?: return@write
        if (recipe.playlist != null) throw ApiProblem(409, "conflict", "This request belongs to a playlist")
        stop(user, id)
        if (recipe.origin == SUGGESTED) execute("UPDATE api_playlist_recipe SET passed=? WHERE user_id=? AND id=?", clock(), user.id, id) else execute("DELETE FROM api_playlist_recipe WHERE user_id=? AND id=?", user.id, id)
        tell(user.id, id)
    }

    /**
     * Puts a request in line: a new playlist, or, for one that is made and asked for in the same words, an update. A new request can come under an id
     * its client made: asked for again, because the answer was lost on the way, it is still one playlist.
     */
    fun make(user: User, id: String, change: Change): JsonObject = db.write {
        // Asked again while it is under way, it goes on as it was asked for.
        if (latest(user.id, id)?.state !in ACTIVE) edit(user, id, change, mayBeNew = true).let {
            if (it.playlist != null && !ctx.access.playlists.may(user.id, it.playlist, PlaylistAction.ChangeSongs)) throw ApiProblem(403, "permission-denied")
            queue(user, it, if (it.playlist != null && it.made?.request == it.request) "update" else "make")
        }
        get(user, id)
    }
    /** Has a model ask back about a few typed words before anything is made. */
    fun ask(user: User, id: String): JsonObject = db.write {
        val recipe = recipe(user.id, id) ?: throw ApiProblem(404, "not-found")
        if (latest(user.id, id)?.state !in ACTIVE) { execute("UPDATE api_playlist_recipe SET questions=NULL WHERE user_id=? AND id=?", user.id, id); queue(user, recipe, "questions") }
        get(user, id)
    }
    private fun Db.Session.queue(user: User, recipe: Recipe, kind: String) {
        if (long("SELECT (SELECT COUNT(*) FROM api_playlist_run WHERE user_id=? AND at>?)+(SELECT COUNT(*) FROM api_playlist_job WHERE user_id=? AND kind<>'ideas' AND state='waiting')", user.id, clock() - DAY, user.id) >= ctx.config.playlistsPerDay) throw ApiProblem(429, "rate-limited", "That was enough playlists for one day")
        if (long("SELECT COUNT(*) FROM api_playlist_job WHERE user_id=? AND state='waiting'", user.id) >= MOST_WAITING) throw ApiProblem(429, "rate-limited", "Too many playlists are waiting")
        execute("INSERT INTO api_playlist_job(id,user_id,recipe_id,kind,state,maker,created) VALUES(?,?,?,?,'waiting',?,?)", UUID.randomUUID().toString(), user.id, recipe.id, kind, recipe.maker, clock())
        execute("DELETE FROM api_playlist_job WHERE user_id=? AND state NOT IN ('waiting','working') AND created<?", user.id, clock() - 90 * DAY)
        tell(user.id, recipe.id)
        ctx.apiEvents.publish(user.id, "playlistJob", j("waiting" to true), setOf(MAKE))
    }
    fun cancel(user: User, id: String): JsonObject = db.write {
        stop(user, id)
        // Other words that were only asked for go too: with them the next update would make the playlist anew.
        recipe(user.id, id)?.made?.let { execute("UPDATE api_playlist_recipe SET request=? WHERE user_id=? AND id=?", it.request, user.id, id) }
        tell(user.id, id); get(user, id)
    }
    private fun Db.Session.stop(user: User, id: String) {
        val job = latest(user.id, id)?.takeIf { it.state in ACTIVE } ?: return
        execute("UPDATE api_playlist_job SET state='cancelled',finished=? WHERE id=?", clock(), job.id); sessions.remove(job.id)
    }

    /** Puts back the list as it was before the last update, unless its owner has changed it since. */
    fun undo(user: User, id: String): JsonObject = db.write {
        val recipe = recipe(user.id, id) ?: throw ApiProblem(404, "not-found")
        val before = recipe.previous; val made = recipe.made; val playlist = recipe.playlist
        if (before == null || made == null || playlist == null || ctx.apiUserData.lines(playlist).map { it.second } != made.songs.map { it.track }) throw ApiProblem(409, "conflict", "There is nothing to undo")
        // A song that has left the library since can't come back, and a list with none left takes nobody's place.
        val here = ctx.apiUserData.lines(playlist).map { it.second }.toSet(); val songs = before.songs.filter { it.track in here || ctx.access.canReadCatalog(user.id, "track", it.track) }
        if (songs.isEmpty()) throw ApiProblem(409, "conflict", "None of the earlier songs is in the library any more")
        val (title, description) = called(playlist, made, before.title, before.description)
        val entries = ctx.apiUserData.put(playlist, user, title, description, songs.map { it.track }, songs.map { it.entry }, songs.map { it.by })
        val now = Version(before.title, before.description, before.request, before.at, songs.zip(entries) { line, entry -> Version.Line(entry, line.track, line.note, line.mine, line.by) }, before.missing)
        execute("UPDATE api_playlist_recipe SET made=?,previous=NULL,request=? WHERE user_id=? AND id=?", now.json().toString(), before.request, user.id, id)
        tell(user.id, id); scope.launch { runCatching { recount(user.id) } }; get(user, id)
    }
    /** What [playlist] is called once its maker calls it [title] and [description]: a name or a description its owner has given it since it was [made] stays. */
    private fun Db.Session.called(playlist: String?, made: Version?, title: String, description: String): Pair<String, String> {
        val now = playlist?.let { single("SELECT name,comment FROM playlist WHERE id=?", it) { row -> row.string("name") to row.stringOrNull("comment").orEmpty() } } ?: return title to description
        return (if (now.first == made?.title) title else now.first) to (if (now.second == made?.description) description else now.second)
    }

    // ---- who is asking -----------------------------------------------------------------------------------------

    fun taste(user: User): JsonObject = db.read {
        val taste = single("SELECT * FROM api_playlist_taste WHERE user_id=?", user.id) { Triple(it.string("about"), Json.parseToJsonElement(it.string("never")), it.stringOrNull("zone")) }
        // The first is the one to suggest, so whoever is away comes last.
        val makers = query("SELECT id,name,MAX(seen) AS seen FROM api_playlist_maker WHERE user_id=? AND seen>? GROUP BY id ORDER BY MAX(seen)>? DESC,MIN(place),id", user.id, clock() - GONE_AFTER, clock() - AWAY_AFTER) { j("id" to it.string("id"), "name" to it.string("name"), "seenAt" to iso(it.long("seen")), "here" to (it.long("seen") > clock() - AWAY_AFTER)) }
        j("makers" to makers, "about" to taste?.first.orEmpty(), "never" to (taste?.second ?: JsonArray(emptyList())), "timeZone" to taste?.third,
            "listening" to query("SELECT source,COUNT(*) AS songs,SUM(plays) AS plays FROM api_playlist_elsewhere WHERE user_id=? GROUP BY source ORDER BY source", user.id) { j("source" to it.string("source"), "songs" to it.long("songs"), "plays" to it.long("plays")) })
    }
    fun describe(user: User, about: String?, never: List<String>?, zone: String?): JsonObject = db.write {
        execute("INSERT OR IGNORE INTO api_playlist_taste(user_id) VALUES(?)", user.id)
        about?.let { execute("UPDATE api_playlist_taste SET about=? WHERE user_id=?", it, user.id) }
        never?.let { execute("UPDATE api_playlist_taste SET never=? WHERE user_id=?", json(it).toString(), user.id) }
        zone?.let { execute("UPDATE api_playlist_taste SET zone=? WHERE user_id=?", it, user.id) }
        taste(user)
    }
    /** Listening from elsewhere, told as often as they like: a song told again replaces what was said of it. */
    fun bring(user: User, source: String, songs: List<Elsewhere>): JsonObject = db.write {
        songs.forEach { execute("INSERT OR REPLACE INTO api_playlist_elsewhere(user_id,source,artist,title,plays,last,added,favorite) VALUES(?,?,?,?,?,?,?,?)", user.id, source, it.artist, it.title, it.plays, it.last, it.added, it.favorite) }
        if (long("SELECT COUNT(*) FROM api_playlist_elsewhere WHERE user_id=?", user.id) > MOST_ELSEWHERE) throw ApiProblem(413, "invalid-request", "Too many songs from elsewhere")
        taste(user)
    }
    fun forget(user: User, source: String) = db.write { execute("DELETE FROM api_playlist_elsewhere WHERE user_id=? AND source=?", user.id, source) }

    /** What would go to the model with a request, for the person asking to read: with a stored one as [change] would leave it, or with one only typed so far. */
    fun ingredients(user: User, id: String?, change: Change): JsonObject {
        val recipe = if (id == null) asked(change) else (db.read { recipe(user.id, id) ?: outline(user, id) } ?: throw ApiProblem(404, "not-found")).with(change)
        val ready = prepare(user, listener(user), recipe, 0)
        val facts = ready.facts + listOf(ready.prompts.listening, ready.prompts.about, ready.prompts.roster).filter { it.text.isNotBlank() } + PlaylistFact("instructions", null, null, PlaylistPrompts.text("curator.md"))
        return j("items" to facts.map { j("kind" to it.kind, "name" to it.name, "count" to it.count, "text" to it.text) })
    }

    // ---- the library, kept while it is used --------------------------------------------------------------------

    private class Held(val library: PlaylistLibrary, val stamp: String, @Volatile var used: Long)
    private val held = HashMap<String, Held>()
    private fun library(user: String): PlaylistLibrary = synchronized(held) {
        val (visible, stamp) = db.read { ctx.access.catalogPredicate(user, "track", "t") to "${string("SELECT value FROM meta WHERE key='last_scan'")} ${long("SELECT COUNT(*) FROM track")}" }
        held[visible]?.takeIf { it.stamp == stamp }?.let { it.used = clock(); return it.library }
        val started = System.nanoTime()
        PlaylistLibrary.read(ctx, visible).also { held[visible] = Held(it, stamp, clock()); log.debug("Library read for playlists: songs={} elapsedMs={}", it.songs.size, (System.nanoTime() - started) / 1_000_000) }
    }
    private fun listener(user: User): PlaylistListener {
        val library = library(user.id)
        return db.read {
            val taste = single("SELECT about,never,zone FROM api_playlist_taste WHERE user_id=?", user.id) { Triple(it.string("about"), Json.parseToJsonElement(it.string("never")).jsonArray.map { name -> name.jsonPrimitive.content }, it.stringOrNull("zone")) }
            val here = query("SELECT item_id,play_count,played,starred,rating FROM annotation WHERE user_id=? AND item_type='song'", user.id) { it.string("item_id") to Heard(it.int("play_count"), it.longOrNull("played")?.takeIf { at -> at > 0 }, (it.longOrNull("starred") ?: 0) > 0, it.int("rating")) }.toMap()
            val elsewhere = query("SELECT * FROM api_playlist_elsewhere WHERE user_id=?", user.id) { Elsewhere(it.string("artist"), it.string("title"), it.int("plays"), it.longOrNull("last"), it.longOrNull("added"), it.bool("favorite")) }
            val zone = runCatching { ZoneId.of(taste?.third!!) }.getOrDefault(ZoneId.systemDefault())
            PlaylistListener(library, taste?.first.orEmpty(), taste?.second.orEmpty(), here, elsewhere, Instant.ofEpochMilli(clock()).atZone(zone))
        }
    }

    // ---- the worker --------------------------------------------------------------------------------------------

    data class MakerName(val id: String, val name: String)
    /** A job somebody is working on. Its token opens the tools of this one job and nothing else, and is gone with it. */
    class Session internal constructor(val job: String, val user: String, val recipe: String?, internal val secret: ByteArray, internal val tools: PlaylistTools?, internal val allowed: () -> Boolean, internal val began: Long) { @Volatile internal var alive = began; @Volatile internal var told = 0L; @Volatile internal var untold = false }
    private val sessions = ConcurrentHashMap<String, Session>()
    private val random = SecureRandom()

    /** The job a token opens, for as long as whoever fetched it may still fetch jobs, and never longer than [LONGEST]. */
    fun session(job: String, token: String): Session? = sessions[job]?.takeIf { MessageDigest.isEqual(it.secret, secret(token)) && clock() - it.began <= LONGEST && it.allowed() }
    private fun secret(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())

    /**
     * The next job for one of [offered], with everything its model needs, or null when there is none. [offered] is everything
     * [worker] can start, the usual maker first; it takes the place of what that worker offered before. Asking in vain writes
     * nothing. A job's tools ask [allowed] at every call.
     */
    fun claim(user: User, worker: String, offered: List<MakerName>, allowed: () -> Boolean = { true }): JsonObject? {
        val known = db.read { query("SELECT id,name FROM api_playlist_maker WHERE user_id=? AND worker=? AND seen>? ORDER BY place", user.id, worker, clock() - SAY_EVERY) { MakerName(it.string("id"), it.string("name")) } }
        if (known != offered) db.write {
            execute("DELETE FROM api_playlist_maker WHERE user_id=? AND (worker=? OR seen<=?)", user.id, worker, clock() - GONE_AFTER)
            offered.forEachIndexed { place, it -> execute("INSERT INTO api_playlist_maker(user_id,worker,id,name,place,seen) VALUES(?,?,?,?,?,?)", user.id, worker, it.id, it.name, place, clock()) }
        }
        if (!db.read { next(user.id, offered) != null || ideasDue(user.id) }) return null
        val job = db.write {
            val next = next(user.id, offered) ?: if (!ideasDue(user.id)) return@write null else UUID.randomUUID().toString().also { execute("INSERT INTO api_playlist_job(id,user_id,kind,state,created) VALUES(?,?,'ideas','waiting',?)", it, user.id, clock()) }
            execute("UPDATE api_playlist_job SET state='working',started=?,attempts=attempts+1 WHERE id=?", clock(), next)
            single("SELECT * FROM api_playlist_job WHERE id=?", next, map = ::job)?.also { if (it.kind != "ideas") { execute("DELETE FROM api_playlist_run WHERE at<=?", clock() - DAY); execute("INSERT INTO api_playlist_run(user_id,at) VALUES(?,?)", user.id, clock()) } }
        } ?: return null
        val ready = try { begin(user, job, allowed) } catch (e: Exception) { log.warn("Preparing a playlist job failed: {}", e.plain()); release(job.id, "server-error"); throw e }
        return db.write {
            if (string("SELECT state FROM api_playlist_job WHERE id=?", job.id) != "working") { sessions.remove(job.id); null } else { job.recipe?.let { tell(user.id, it) }; ready }
        }
    }
    private fun Db.Session.next(user: String, offered: List<MakerName>): String? = query("SELECT id,maker FROM api_playlist_job WHERE user_id=? AND state='waiting' ORDER BY kind='questions' DESC,kind='ideas',created", user) { it.string("id") to it.stringOrNull("maker") }.firstOrNull { (_, maker) -> maker == null || offered.any { it.id == maker } }?.first
    /** New ideas once a day at most, and only for somebody who has listened since the last ones. */
    private fun Db.Session.ideasDue(user: String): Boolean {
        val last = single("SELECT MAX(created) AS at FROM api_playlist_job WHERE user_id=? AND kind='ideas'", user) { it.longOrNull("at") } ?: return long("SELECT COUNT(*) FROM track") > 0
        return last < clock() - IDEAS_EVERY && long("SELECT COALESCE(MAX(played),0) FROM annotation WHERE user_id=?", user) > last
    }

    private fun begin(user: User, job: Job, allowed: () -> Boolean): JsonObject {
        val listener = listener(user); val recipe = job.recipe?.let { id -> db.read { recipe(user.id, id) } }
        val request = recipe?.request.orEmpty(); val seed = job.id.hashCode().toLong()
        lateinit var system: String; lateinit var prompt: String; var tools: PlaylistTools? = null
        when (job.kind) {
            "ideas" -> {
                val (have, passed) = db.read { query("SELECT name FROM playlist WHERE owner_id=? ORDER BY changed DESC LIMIT 60", user.id) { it.string("name") } to query("SELECT title FROM api_playlist_recipe WHERE user_id=? AND origin='$SUGGESTED' AND playlist_id IS NULL AND title IS NOT NULL ORDER BY created DESC LIMIT 60", user.id) { it.string("title") } }
                system = PlaylistPrompts.text("ideas.md"); prompt = PlaylistPrompts(listener, PlaylistTools(db, listener, seed)).outline(have, passed)
            }
            "questions" -> { system = PlaylistPrompts.text("questions.md"); prompt = PlaylistPrompts(listener, PlaylistTools(db, listener, seed)).outline() + "\n\nThey typed:\n$request" }
            else -> prepare(user, listener, recipe!!, seed).let { tools = it.tools; system = it.prompts.system(); prompt = it.prompt }
        }
        val token = "dulcet_job_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        sessions[job.id] = Session(job.id, user.id, job.recipe, secret(token), tools, allowed, clock())
        return j("id" to job.id, "kind" to job.kind, "maker" to job.maker, "system" to system, "prompt" to prompt, "tools" to if (tools == null) null else j("path" to "/dulcet/v1/playlist-jobs/${job.id}/mcp", "token" to token), "aliveEverySeconds" to 20)
    }
    private class Ready(val tools: PlaylistTools, val prompts: PlaylistPrompts, val facts: List<PlaylistFact>, val prompt: String)
    /** Everything a playlist is made from. Asked for in the words it was made with, that includes the list as it is now and what has come since. */
    private fun prepare(user: User, listener: PlaylistListener, recipe: Recipe, seed: Long): Ready {
        fun playlist(id: String) = db.read { ctx.apiUserData.resource("playlist", id, Principal(user, "", null, emptySet()))?.let { it.getValue("name").jsonPrimitive.content to ctx.apiUserData.lines(id).map { line -> line.second } } }
        val request = recipe.request; val made = recipe.made?.takeIf { it.request == recipe.request }
        if (recipe.playlist == null || made == null) {
            val tools = PlaylistTools(db, listener, seed); val prompts = PlaylistPrompts(listener, tools); val facts = prompts.facts(request, recipe.seeds, ::playlist)
            return Ready(tools, prompts, facts, prompts.request(request, recipe.title, facts))
        }
        val (name, lines) = db.read { string("SELECT name FROM playlist WHERE id=?", recipe.playlist) to ctx.apiUserData.lines(recipe.playlist) }
        val library = listener.library; val (own, gone) = changes(made, lines); val songs = lines.mapNotNull { library.songOf[it.second] }.distinct()
        val mine = own.mapNotNull { library.songOf[it] }.toSet(); val removed = (gone + recipe.removed).mapNotNull { library.songOf[it] }.toSet() - songs.toSet()
        val notes = made.songs.mapNotNull { line -> library.songOf[line.track]?.let { it to line.note } }.toMap()
        val tools = PlaylistTools(db, listener, seed, notes, mine, removed); val prompts = PlaylistPrompts(listener, tools)
        val facts = prompts.facts(request, recipe.seeds, ::playlist) + prompts.since(name ?: made.title, made.description, songs, notes, mine, removed, made.at)
        return Ready(tools, prompts, facts, prompts.update(request, facts))
    }
    /** The tracks an owner put in by hand, in whatever state of the list, and the ones they took out since [made]. A song keeps its entry wherever it moves. */
    private fun changes(made: Version, lines: List<Pair<String, String>>): Pair<Set<String>, Set<String>> {
        val entries = lines.map { it.first }.toSet(); val tracks = lines.map { it.second }.toSet(); val before = made.songs.map { it.entry }.toSet(); val had = made.songs.map { it.track }.toSet()
        val own = lines.filter { (entry, track) -> entry !in before && track !in had }.map { it.second } + made.songs.filter { it.mine && it.track in tracks }.map { it.track }
        return own.toSet() to made.songs.filter { it.entry !in entries && it.track !in tracks }.map { it.track }.toSet()
    }

    /** One call of a job's tools: the answer and whether it went wrong. */
    fun call(session: Session, name: String, args: JsonObject): Pair<String, Boolean> {
        session.alive = clock()
        val answer = session.tools?.call(name, args) ?: ("This job has no tools." to true)
        session.untold = true; if (clock() - session.told >= TELL_EVERY) tellLater(session)
        return answer
    }
    /** Whether the job is still wanted. */
    fun alive(user: User, job: String): String {
        val state = db.read { single("SELECT state FROM api_playlist_job WHERE id=? AND user_id=?", job, user.id) { it.string("state") } }
        val session = sessions[job]?.takeIf { it.user == user.id }
        if (state == "working") session?.alive = clock() else if (session != null) sessions.remove(job)
        return state ?: throw ApiProblem(404, "not-found")
    }

    /** The worker is through: its list goes in place, or what it [said] is read. Told twice, the second time changes nothing. */
    fun finish(user: User, id: String, worked: Boolean, said: String, isFull: Boolean = false): String {
        val session = sessions[id]?.takeIf { it.user == user.id }
        val job = db.read { single("SELECT * FROM api_playlist_job WHERE id=? AND user_id=?", id, user.id, map = ::job) }
        // A job goes with its playlist, when that is deleted.
        if (job == null) { if (session != null) sessions.remove(id); throw ApiProblem(404, "not-found") }
        if (job.state != "working" || session == null) { sessions.remove(id); return job.state }
        val ideas = if (job.kind == "ideas") try { ideas(user, said) } catch (_: IllegalArgumentException) { emptyList() } else emptyList()
        return db.write {
            if (string("SELECT state FROM api_playlist_job WHERE id=?", id) != "working") return@write string("SELECT state FROM api_playlist_job WHERE id=?", id) ?: "cancelled"
            val problem = try {
                when (job.kind) {
                    "ideas" -> if (keep(user, ideas)) null else "no-answer"
                    "questions" -> if (keepQuestions(user, job.recipe!!, said)) null else "no-answer"
                    else -> session.tools.let { tools -> val draft = tools?.draft; if (draft != null && place(user, job.recipe!!, draft, tools.own)) null else if (worked) "no-playlist" else if (isFull) "maker-full" else "maker-failed" }
                }
            } catch (_: IllegalArgumentException) { "no-answer" } catch (_: ApiProblem) { "not-allowed" }
            execute("UPDATE api_playlist_job SET state=?,problem=?,finished=? WHERE id=?", if (problem == null) "done" else "failed", problem, clock(), id)
            sessions.remove(id); job.recipe?.let { tell(user.id, it) }
            if (problem == null) "done" else "failed"
        }
    }
    /** Puts [draft] in place and says whether anything of it is left to hear: a scan can have taken songs away since it was saved. [mine] are the songs their owner had put in when the job began. */
    private fun Db.Session.place(user: User, id: String, draft: PlaylistDraft, mine: Set<Song>): Boolean {
        val recipe = recipe(user.id, id) ?: return false; val made = recipe.made; val same = made?.request == recipe.request; val lines = recipe.playlist?.let { ctx.apiUserData.lines(it) }.orEmpty()
        val (own, out) = if (made == null) emptySet<String>() to emptySet() else changes(made, lines)
        val gone = out + mine.filter { song -> lines.none { it.second in song.copies } }.map { it.track }
        fun here(track: String) = ctx.access.canReadCatalog(user.id, "track", track)
        // A song that stays keeps the copy that was in the list. One that was taken out while the model worked stays out.
        val drafted = draft.songs.mapNotNull { (song, note) ->
            val there = lines.firstOrNull { it.second in song.copies }?.second
            if (same && there == null && song.copies.any(gone::contains)) null else (listOf(there, song.track) + song.copies).firstOrNull { it != null && here(it) }?.let { it to note }
        }
        if (drafted.isEmpty()) return false
        // What was put in meanwhile stays in, and so does a song that can't be heard at the moment, which the model never saw.
        val songs = if (same) keeping(drafted, lines.map { it.second }.filter { it in own || !here(it) }.toSet(), lines.map { it.second }) { track -> made!!.songs.firstOrNull { it.track == track }?.note.orEmpty() } else drafted
        val title = recipe.title ?: if (same) made!!.title else draft.title
        val (name, description) = called(recipe.playlist, made, title, draft.description)
        val adders = recipe.playlist?.let { ctx.apiUserData.adders(it) }.orEmpty()
        // With the very songs it had there is nothing to undo.
        val before = if (made == null || recipe.playlist == null || songs.map { it.first } == lines.map { it.second }) null else Version(made.title, made.description, made.request, made.at, lines.map { (entry, track) -> Version.Line(entry, track, made.songs.firstOrNull { it.entry == entry || it.track == track }?.note.orEmpty(), track in own, adders[entry]) }, made.missing)
        val playlist = recipe.playlist ?: UUID.randomUUID().toString()
        val entries = ctx.apiUserData.put(playlist, user, name, description, songs.map { it.first }, songs.map { (track) -> lines.firstOrNull { it.second == track }?.first })
        val next = Version(title, draft.description, recipe.request, clock(), songs.zip(entries) { (track, note), entry -> Version.Line(entry, track, note, same && track in own) }, json(draft.missing.map { (artist, name) -> j("artist" to artist, "title" to name) }).jsonArray)
        execute("UPDATE api_playlist_recipe SET playlist_id=?,made=?,previous=?,removed=?,new_songs=0,expires=NULL WHERE user_id=? AND id=?", playlist, next.json().toString(), before?.json()?.toString(), json(if (same) recipe.removed + gone else emptySet()).toString(), user.id, id)
        return true
    }
    /** [list] with those of [stay] that it leaves out, each behind the song it follows in the list as it is [now]; what stands at the end there stays at the end. */
    private fun keeping(list: List<Pair<String, String>>, stay: Set<String>, now: List<String>, note: (String) -> String): List<Pair<String, String>> {
        val kept = list.toMutableList(); fun at(track: String) = kept.indexOfLast { it.first == track }
        now.forEachIndexed { i, track ->
            if (track !in stay || at(track) >= 0) return@forEachIndexed
            val last = now.drop(i + 1).all { at(it) < 0 }
            kept.add(if (last) kept.size else (now.take(i).map(::at).lastOrNull { it >= 0 } ?: -1) + 1, track to note(track))
        }
        return kept
    }
    private fun answer(said: String): JsonObject = said.indexOf('{').let { from -> if (from < 0) throw IllegalArgumentException() else Json.parseToJsonElement(said.substring(from, said.lastIndexOf('}') + 1)).jsonObject }
    private fun JsonObject.said(name: String, most: Int): String? = (get(name) as? JsonPrimitive)?.contentOrNull?.trim()?.take(most)?.takeIf(String::isNotEmpty)
    private class Idea(val title: String, val request: String, val because: String?, val seeds: List<PlaylistSeed>)
    /** The ideas in what was [said]. A song an idea names and that isn't here is left out; with none left it starts from the artists it names. */
    private fun ideas(user: User, said: String): List<Idea> = listener(user).let { listener ->
        (answer(said)["ideas"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { idea ->
            val songs = (idea["songs"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.take(8).mapNotNull { named ->
                val at = named.lastIndexOf(" – ").takeIf { it > 0 } ?: named.lastIndexOf(" - ").takeIf { it > 0 } ?: return@mapNotNull null
                listener.library.recording(named.substring(at + 3), named.substring(0, at))
            }
            val request = idea.said("request", 1000) ?: return@mapNotNull null
            val seeds = songs.distinct().map { PlaylistSeed("track", it.track) }.ifEmpty { listener.named(request).take(3).map { PlaylistSeed("artist", it.id) } }
            Idea(idea.said("title", 80) ?: return@mapNotNull null, request, idea.said("because", 120), seeds)
        }
    }
    private fun Db.Session.keep(user: User, thought: List<Idea>): Boolean {
        val had = (query("SELECT name FROM playlist WHERE owner_id=?", user.id) { it.string("name") } + query("SELECT title FROM api_playlist_recipe WHERE user_id=? AND title IS NOT NULL", user.id) { it.string("title") }).map(::fold).toMutableSet()
        val ideas = thought.filter { had.add(fold(it.title)) }.take(MOST_OUTLINES)
        val now = clock()
        ideas.forEachIndexed { i, idea -> execute("INSERT INTO api_playlist_recipe(user_id,id,origin,title,request,seeds,because,created,expires) VALUES(?,?,'$SUGGESTED',?,?,?,?,?,?)", user.id, UUID.randomUUID().toString(), idea.title, idea.request, written(idea.seeds), idea.because, now - i, now + IDEAS_LAST) }
        // Passed ones are kept a while, so that they don't come back.
        execute("DELETE FROM api_playlist_recipe WHERE user_id=? AND origin='$SUGGESTED' AND playlist_id IS NULL AND created<? AND id NOT IN (SELECT recipe_id FROM api_playlist_job WHERE user_id=? AND recipe_id IS NOT NULL AND state IN ('waiting','working'))", user.id, now - 60 * DAY, user.id)
        if (ideas.isNotEmpty()) tell(user.id, null)
        return ideas.isNotEmpty()
    }
    private fun Db.Session.keepQuestions(user: User, id: String, said: String): Boolean {
        val answer = answer(said)
        val questions = (answer["questions"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }.mapNotNull { one -> j("question" to (one.said("q", 200) ?: return@mapNotNull null), "answers" to (one["a"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.take(80) }.take(4).ifEmpty { return@mapNotNull null }) }.take(3)
        execute("UPDATE api_playlist_recipe SET questions=? WHERE user_id=? AND id=?", j("questions" to questions, "request" to answer.said("request", 1000)).toString(), user.id, id)
        return questions.isNotEmpty() || answer.said("request", 1000) != null
    }

    // ---- looking after jobs and lists --------------------------------------------------------------------------

    /** A job whose worker went silent counts with what it had saved, or goes back in line, a few times. */
    private fun release(id: String, problem: String) = db.write {
        sessions.remove(id)
        if (execute("UPDATE api_playlist_job SET state='failed',problem=?,finished=? WHERE id=? AND state='working' AND (attempts>=$MOST_ATTEMPTS OR kind='ideas')", problem, clock(), id) == 0) execute("UPDATE api_playlist_job SET state='waiting' WHERE id=? AND state='working'", id)
        single("SELECT user_id,recipe_id FROM api_playlist_job WHERE id=? AND recipe_id IS NOT NULL", id) { it.string("user_id") to it.string("recipe_id") }?.let { (user, recipe) -> tell(user, recipe) }
        Unit
    }
    internal fun tidy() {
        for (session in sessions.values) runCatching {
            if (clock() - session.alive > SILENT_AFTER || clock() - session.began > LONGEST) { val user = ctx.users.byId(session.user); if (session.tools?.draft != null && user != null) finish(user, session.job, true, "") else release(session.job, "maker-stopped") }
            else if (session.untold && clock() - session.told >= TELL_EVERY) tellLater(session)
        }.onFailure { log.warn("Looking after a playlist job failed: {}", it.plain()) }
        synchronized(held) { held.values.removeIf { clock() - it.used > KEEP_LIBRARY } }
        if (scanned > 0 && clock() - scanned >= SETTLE) { scanned = 0; countNow() }
    }
    internal fun countNow() = db.read { query("SELECT DISTINCT user_id FROM api_playlist_recipe WHERE playlist_id IS NOT NULL") { it.string("user_id") } }.forEach(::recount)
    @Volatile private var scanned = 0L
    /** Called after a scan changed the library: how many new songs there are for each list is counted once it has settled. */
    fun libraryChanged() { scanned = clock() }
    /** Counts, for each made list of [user], the songs by its artists that came since it was made. */
    private fun recount(user: String) {
        val account = ctx.users.byId(user) ?: return; val listener = listener(account); val songs = listener.library.songs.filter { it.kind == PlaylistLibrary.Kind.SONG && listener.wanted(it) }.groupBy(Song::artistId)
        val counts = db.read { query("SELECT * FROM api_playlist_recipe WHERE user_id=? AND playlist_id IS NOT NULL", user, map = ::recipe).mapNotNull { recipe ->
            val since = recipe.made?.at ?: return@mapNotNull null; val now = ctx.apiUserData.lines(recipe.playlist!!).mapNotNull { listener.library.songOf[it.second] }.toSet()
            val new = now.map { it.artistId }.toSet().sumOf { artist -> songs[artist].orEmpty().count { it.created > since && it !in now && it.copies.none(recipe.removed::contains) } }
            if (new == recipe.newSongs) null else recipe.id to new
        } }
        if (counts.isNotEmpty()) db.write { counts.forEach { (id, new) -> execute("UPDATE api_playlist_recipe SET new_songs=? WHERE user_id=? AND id=?", new, user, id); tell(user, id) } }
    }

    /** Says that something about [recipe], or about the list of outlines, changed; the app reads the rest. */
    private fun tell(user: String, recipe: String?, more: JsonObject = j()) = ctx.apiEvents.publish(user, "playlistRecipe", JsonObject(j("recipeId" to recipe) + more), setOf("user:read"))
    private fun tellLater(session: Session) {
        val tools = session.tools ?: return; val recipe = session.recipe ?: return
        session.told = clock(); session.untold = false
        scope.launch { runCatching { tell(session.user, recipe, j("state" to "working", "progress" to j("step" to tools.step, "considered" to tools.seen.size))) } }
    }
    private fun written(seeds: List<PlaylistSeed>) = json(seeds.map { j("type" to it.type, "id" to it.id) }).toString()
    private fun seeds(value: JsonElement) = value.jsonArray.map { it.jsonObject }.map { PlaylistSeed(it.getValue("type").jsonPrimitive.content, it.getValue("id").jsonPrimitive.content) }

    companion object {
        const val MAKE = "playlist:make"
        const val ARTIST = "artist:"
        private const val SUGGESTED = "suggested"
        private val ACTIVE = setOf("waiting", "working")
        private const val ENOUGH_SONGS = 10
        private const val MOST_OUTLINES = 12
        private const val MOST_REQUESTS = 200
        private const val MOST_WAITING = 20
        private const val MOST_ATTEMPTS = 3
        private const val MOST_ELSEWHERE = 200_000
        private const val SECOND = 1000L
        private const val MINUTE = 60 * SECOND
        private const val DAY = 24 * 60 * MINUTE
        private const val LOOK_EVERY = 5 * SECOND
        private const val TELL_EVERY = 2 * SECOND
        private const val SILENT_AFTER = 3 * MINUTE
        private const val LONGEST = 60 * MINUTE
        private const val SETTLE = MINUTE
        private const val KEEP_LIBRARY = 30 * MINUTE
        private const val SAY_EVERY = 10 * MINUTE
        /** Longer than this and the app says the maker is away; longer than [GONE_AFTER] and there is none. */
        private const val AWAY_AFTER = 15 * MINUTE
        private const val GONE_AFTER = 14 * DAY
        private const val IDEAS_EVERY = DAY
        private const val IDEAS_LAST = 4 * DAY
    }
}
