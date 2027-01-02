package com.legitimateapps.dulcet.server.wishlist

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.scan.firstImportGoesOn
import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.auth.PasswordVault
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.discover.*
import com.legitimateapps.dulcet.server.v1.*
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*

/**
 * Hands requested albums to a program that can find them (spec §30.7). It knows what is wanted and what became
 * of it, and nothing of any such program: the server's own Lidarr worker claims and finishes jobs through the
 * same functions as a worker outside.
 *
 * A wish that may go out has an order; the order leads to the job for its album. Wishes for one album share it.
 */
class WishJobs(private val ctx: ServerContext, private val clock: () -> Long = System::currentTimeMillis) : AutoCloseable {
    /** Who asks. [inside] is the server's own worker; anyone else is a token, read again inside the transaction. */
    class Worker private constructor(val token: String, val inside: String?, private val principal: Principal?) {
        constructor(principal: Principal) : this(principal.tokenId, null, principal)
        constructor(inside: String) : this("inside:$inside", inside, null)
        val seesAll get() = principal != null && "admin" in principal.scopes
        internal fun live(ctx: ServerContext): Worker = if (principal == null) this else Worker(ctx.apiAuth.live(principal, SCOPE))
    }
    data class Delivery(val to: String, val approval: Boolean, val fromStart: Boolean)
    /** The stored connection to one outside program; the key leaves only towards [url]. */
    class Connection(val url: String?, val rootFolder: String?, val qualityProfile: Int?, val metadataProfile: Int?, private val key: String?) {
        val hasKey get() = key != null
        internal fun key() = key
        override fun toString() = "Connection(configured=${url != null})"
    }
    private data class Job(
        val id: String, val mbid: String, val title: String, val artist: String?, val artistMbid: String?, val year: Int?, val state: String,
        val reported: String?, val worker: Pair<String, String>?, val token: String?, val taken: Boolean, val reference: String?, val note: String?,
        val failures: Int, val created: Long, val updated: Long,
    )

    private val db get() = ctx.db
    private val vault = PasswordVault.fromDataFolder(ctx.config.dataFolder)
    private val wakeups = Channel<Unit>(Channel.CONFLATED)
    /** Set inside a transaction; whoever listens is woken once it is committed. */
    private val news = java.util.concurrent.atomic.AtomicBoolean()
    private val log = org.slf4j.LoggerFactory.getLogger(WishJobs::class.java)
    @Volatile private var closed = false
    /** Told that there may be something to claim; the server's own worker listens here. */
    var onWaiting: () -> Unit = {}

    init {
        db.write {
            execute("""CREATE TABLE IF NOT EXISTS api_wish_job(id TEXT PRIMARY KEY,mbid TEXT NOT NULL UNIQUE,title TEXT NOT NULL,artist TEXT,artist_mbid TEXT,year INTEGER,state TEXT NOT NULL,reported TEXT,worker_id TEXT,worker_name TEXT,token TEXT,taken INTEGER NOT NULL DEFAULT 0,reference TEXT,note TEXT,failures INTEGER NOT NULL DEFAULT 0,next_attempt INTEGER NOT NULL DEFAULT 0,announced INTEGER NOT NULL DEFAULT 0,alive INTEGER,created INTEGER NOT NULL,updated INTEGER NOT NULL)""")
            execute("CREATE INDEX IF NOT EXISTS api_wish_job_state ON api_wish_job(state,created)")
            execute("""CREATE TABLE IF NOT EXISTS api_wish_order(wish_id TEXT PRIMARY KEY REFERENCES wishlist_wish(id) ON DELETE CASCADE,job_id TEXT REFERENCES api_wish_job(id),approved INTEGER NOT NULL,next_attempt INTEGER NOT NULL DEFAULT 0,unmatched INTEGER NOT NULL DEFAULT 0) WITHOUT ROWID""")
            execute("CREATE INDEX IF NOT EXISTS api_wish_order_job ON api_wish_order(job_id)")
            execute("""CREATE TABLE IF NOT EXISTS api_wish_delivery(id INTEGER PRIMARY KEY CHECK(id=1),target TEXT NOT NULL DEFAULT 'off',approval INTEGER NOT NULL DEFAULT 0,lidarr_url TEXT,lidarr_key BLOB,root_folder TEXT,quality_profile INTEGER,metadata_profile INTEGER)""")
            execute("INSERT OR IGNORE INTO api_wish_delivery(id) VALUES(1)")
        }
        db.afterCommit { if (news.getAndSet(false)) wake() }
    }

    // ---- running -------------------------------------------------------------------------------------------------

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while (isActive && !closed) {
                try { drain() } catch (e: CancellationException) { throw e } catch (_: Exception) { log.warn("wish jobs deferred; nothing is lost") }
                withTimeoutOrNull(TIDY_EVERY) { wakeups.receiveCatching() }
            }
        }
    }
    fun wake() { if (!closed) { wakeups.trySend(Unit); onWaiting() } }
    override fun close() { closed = true; wakeups.close() }

    /** Jobs whose worker fell silent, retries that are due, and songs whose album isn't known yet. */
    suspend fun drain() {
        if (closed || !ctx.config.discover.wishlistEnabled) return
        tidy()
        if (delivery().to != OFF) findAlbums()
    }

    private fun tidy() {
        val now = clock()
        val due = db.read { long("SELECT COUNT(*) FROM api_wish_job WHERE (state='working' AND alive<?) OR (state='waiting' AND announced=0 AND next_attempt<=?)", now - SILENT_AFTER, now) + long("SELECT COUNT(*) FROM api_wish_job j WHERE $DESERTED") }
        if (due == 0L) return
        db.write {
            execute("UPDATE api_wish_job SET state='waiting',announced=0,next_attempt=0,updated=? WHERE state='working' AND alive<?", now, now - SILENT_AFTER)
            settle(this)
            query("SELECT * FROM api_wish_job WHERE state='waiting' AND announced=0 AND next_attempt<=?", now, map = ::job).forEach { announce(this, it.id) }
        }
        onWaiting()
    }

    /** The MusicBrainz album of a song, or of an album from another catalogue. Without a certain one the wish stays with the administrators and is looked for again later. */
    private suspend fun findAlbums() {
        val waiting = db.read { query("SELECT w.* FROM api_wish_order o JOIN wishlist_wish w ON w.id=o.wish_id WHERE o.approved=1 AND o.job_id IS NULL AND o.next_attempt<=? AND w.state<>'fulfilled' ORDER BY w.added LIMIT 20", clock(), map = ctx.wishlist.store::row) }
        for (wish in waiting) {
            val isrc = wish.externalIds[SONG_ISRC].takeIf { wish.kind == DiscoverKind.Song }
            val found = try {
                when {
                    wish.kind == DiscoverKind.Album -> ctx.albumIdentity.find(wish.externalIds.getValue(DEEZER_ALBUM), wish.snapshot.title, wish.snapshot.artist)?.let { SongAlbum(it, null) }
                    isrc != null -> ctx.songIdentity.find(isrc, wish.snapshot.artist, wish.source.id?.takeIf { wish.source.type == "album" }?.let(ctx.discover::albumShown))
                    else -> ctx.musicBrainz.albumOfSong(wish.externalIds.getValue(DiscoverKind.Song.registryKey)).value?.let { SongAlbum(it, null) }
                }
            }
                catch (_: UpstreamNotFound) { null }
                catch (e: UpstreamUnavailable) {
                    db.write { execute("UPDATE api_wish_order SET next_attempt=? WHERE wish_id=?", clock() + (e.retryAfterMillis ?: 60_000).coerceIn(5_000, 3_600_000), wish.id) }
                    continue
                }
            db.write {
                val now = single("SELECT w.* FROM api_wish_order o JOIN wishlist_wish w ON w.id=o.wish_id WHERE w.id=? AND o.approved=1 AND o.job_id IS NULL AND w.state<>'fulfilled'", wish.id, map = ctx.wishlist.store::row) ?: return@write
                val album = found?.album
                if (now.kind == DiscoverKind.Album || isrc != null) {
                    if (now.externalIds[DiscoverKind.Album.registryKey] != null) { if (isrc != null && album != null) join(this, now, album)?.let { (state, note) -> ctx.wishlist.report(this, now, state, note) }; return@write }
                    if (album != null) found(this, now, album, found.recordingMbid)
                    else { execute("UPDATE api_wish_order SET unmatched=1,next_attempt=? WHERE wish_id=?", clock() + LOOK_AGAIN, now.id); ctx.wishlist.touch(this, now) }
                }
                else if (album == null) { execute("DELETE FROM api_wish_order WHERE wish_id=?", now.id); ctx.wishlist.report(this, now, "unavailable", null) }
                else {
                    val state = join(this, now, album)
                    if (state != null) ctx.wishlist.report(this, now, state.first, state.second)
                }
            }
        }
        if (waiting.isNotEmpty()) onWaiting()
    }
    /** An album from another catalogue, or the one a song is on, is known at MusicBrainz now, so it can go out if it may. */
    internal fun found(s: Db.Session, wish: Wish, album: DiscoverItem, recording: String? = null) {
        val earlier = (if (wish.kind == DiscoverKind.Album) album.externalIds.getValue(DiscoverKind.Album.registryKey) else recording)?.let { ctx.wishlist.store.target(s, wish.userId, wish.kind, it) }
        val agreed = earlier != null && s.long("SELECT COUNT(*) FROM api_wish_order WHERE wish_id=? AND approved=1", earlier.id) > 0
        val known = ctx.wishlist.identify(s, wish, album, recording)
        s.execute("UPDATE api_wish_order SET unmatched=0,next_attempt=0,approved=MAX(approved,?) WHERE wish_id=?", agreed, wish.id)
        if (delivery(s).to != OFF && s.long("SELECT COUNT(*) FROM api_wish_order WHERE wish_id=? AND approved=1", wish.id) > 0)
            join(s, known, album)?.let { (state, note) -> ctx.wishlist.report(s, known, state, note) }
        settle(s)
    }
    internal fun match(wish: Wish): String? = when {
        wish.kind.openKey?.let { wish.externalIds[it] } == null -> null
        wish.externalIds[DiscoverKind.Album.registryKey] != null -> "found"
        db.read { long("SELECT COUNT(*) FROM api_wish_order WHERE wish_id=? AND unmatched=1", wish.id) } > 0 -> "none"
        else -> "pending"
    }

    // ---- what the wishes say ---------------------------------------------------------------------------------------

    /** A wish was made or is wanted again. Returns what its album's job already says of it, for a wish that joins one under way. */
    internal fun wished(s: Db.Session, wish: Wish, approved: Boolean? = null): Pair<String, String?>? {
        val delivery = delivery(s)
        if (delivery.to == OFF || wish.kind == DiscoverKind.Artist) return null
        val goes = approved ?: (!delivery.approval || s.long("SELECT is_admin FROM user WHERE id=?", wish.userId) == 1L)
        s.execute("INSERT INTO api_wish_order(wish_id,approved) VALUES(?,?) ON CONFLICT(wish_id) DO UPDATE SET approved=MAX(approved,excluded.approved),next_attempt=0", wish.id, goes)
        // Agreed to once is agreed to: a wish that is wanted again after a wrong match doesn't wait a second time.
        return if (goes || s.long("SELECT approved FROM api_wish_order WHERE wish_id=?", wish.id) == 1L) send(s, wish) else null
    }
    /** An administrator set the state by hand: `wanted` asks again, `unavailable` gives it up. Any other state only says how it stands. */
    internal fun setByHand(s: Db.Session, wish: Wish, state: String) {
        if (state == "wanted") wished(s, wish, approved = true) else if (state == "unavailable") { s.execute("DELETE FROM api_wish_order WHERE wish_id=?", wish.id); settle(s) }
    }
    /** After a wish was withdrawn or fulfilled: a job nobody waits for any more is over. */
    internal fun settle(s: Db.Session) {
        s.query("SELECT j.* FROM api_wish_job j WHERE $DESERTED", map = ::job).forEach { job ->
            val arrived = s.long("SELECT COUNT(*) FROM api_wish_order o JOIN wishlist_wish w ON w.id=o.wish_id WHERE o.job_id=? AND w.state='fulfilled'", job.id) > 0
            s.execute("UPDATE api_wish_job SET state=?,updated=? WHERE id=?", if (arrived) "done" else "cancelled", clock(), job.id)
            if (!arrived) publish(s, job.id, "cancelled")
        }
    }
    /** Null where nobody has to agree first. */
    internal fun waitsForApproval(wishId: String): Boolean? = db.read {
        val delivery = delivery(this)
        if (delivery.to == OFF || !delivery.approval) null else long("SELECT COUNT(*) FROM api_wish_order WHERE wish_id=? AND approved=0", wishId) > 0
    }

    private fun send(s: Db.Session, wish: Wish): Pair<String, String?>? {
        // Which album a song is on, or which one another catalogue means, is looked up first.
        val album = wish.externalIds[DiscoverKind.Album.registryKey].takeIf { wish.kind == DiscoverKind.Album } ?: run { news.set(true); return null }
        return join(s, wish, DiscoverItem(kind = DiscoverKind.Album, title = wish.snapshot.title, artist = wish.snapshot.artist, year = wish.snapshot.year,
            externalIds = listOfNotNull(DiscoverKind.Album.registryKey to album, mbidOrNull(wish.externalIds[DiscoverKind.Artist.registryKey])?.let { DiscoverKind.Artist.registryKey to it }).toMap()))
    }

    private fun join(s: Db.Session, wish: Wish, album: DiscoverItem): Pair<String, String?>? {
        val mbid = album.externalIds.getValue(DiscoverKind.Album.registryKey)
        val now = clock()
        val job = s.single("SELECT * FROM api_wish_job WHERE mbid=?", mbid, map = ::job)
        val id = job?.id ?: "wj_${UUID.randomUUID()}"
        if (job == null) s.execute("INSERT INTO api_wish_job(id,mbid,title,artist,artist_mbid,year,state,created,updated) VALUES(?,?,?,?,?,?,'waiting',?,?)", id, mbid, album.title, album.artist, album.externalIds[DiscoverKind.Artist.registryKey], album.year, now, now)
        s.execute("UPDATE api_wish_order SET job_id=? WHERE wish_id=?", id, wish.id)
        when (job?.state) {
            "waiting", "working" -> return null
            "taken" -> return (job.reported ?: "requested") to job.note
            null -> announce(s, id)
            else -> {
                s.execute("DELETE FROM api_wish_order WHERE job_id=? AND wish_id<>? AND wish_id IN (SELECT id FROM wishlist_wish WHERE state='unavailable')", id, wish.id)
                s.execute("UPDATE api_wish_job SET state='waiting',reported=NULL,worker_id=NULL,worker_name=NULL,token=NULL,taken=0,reference=NULL,note=NULL,failures=0,next_attempt=0,alive=NULL,updated=? WHERE id=?", now, id)
                announce(s, id)
            }
        }
        return null
    }

    /** Whether there is an album to hand out now. */
    fun waiting(): Boolean = db.read { !firstImportGoesOn() && long("SELECT COUNT(*) FROM api_wish_job WHERE (state='waiting' AND next_attempt<=?) OR (state='working' AND alive<?)", clock(), clock() - SILENT_AFTER) > 0 }

    // ---- what a worker does ------------------------------------------------------------------------------------------

    /** The oldest album waiting, or null. Asking in vain writes nothing. What has come to the server meanwhile is closed, not handed out. */
    suspend fun claim(asking: Worker, workerId: String, workerName: String): JsonObject? {
        val passed = mutableSetOf<String>()
        while (true) {
            val now = clock()
            val next = db.read {
                val worker = asking.live(ctx)
                if (delivery(this).to != (worker.inside ?: WORKER) || firstImportGoesOn()) null
                else query("SELECT * FROM api_wish_job WHERE (state='waiting' AND next_attempt<=?) OR (state='working' AND alive<?) ORDER BY created,id", now, now - SILENT_AFTER, map = ::job).firstOrNull { it.id !in passed }
            } ?: return null
            try {
                if (arrived(next)) continue
                // A second copy of what is here could only take its place, whoever may see it.
                if (db.read { wishes(this, next.id) }.any { ctx.wishFulfilment.isInTheHouse(it) }) {
                    db.write { execute("UPDATE api_wish_job SET state='waiting',next_attempt=?,updated=? WHERE id=? AND ((state='waiting' AND next_attempt<=?) OR (state='working' AND alive<?))", now + LOOK_AGAIN, now, next.id, now, now - SILENT_AFTER) }
                    passed += next.id; continue
                }
            } catch (e: CancellationException) { throw e }
              catch (_: UpstreamUnavailable) { passed += next.id; continue }
              catch (e: Exception) { log.warn("Passing over wish job {}: {}", next.id, e.plain()); passed += next.id; continue }
            val taken = try {
                db.write {
                    val worker = asking.live(ctx)
                    if (delivery(this).to != (worker.inside ?: WORKER)) return@write null
                    val got = execute("UPDATE api_wish_job SET state='working',worker_id=?,worker_name=?,token=?,taken=0,reference=NULL,alive=?,updated=? WHERE id=? AND ((state='waiting' AND next_attempt<=?) OR (state='working' AND alive<?))", workerId, workerName, worker.token, now, now, next.id, now, now - SILENT_AFTER)
                    if (got > 0) json(this, single("SELECT * FROM api_wish_job WHERE id=?", next.id, map = ::job)!!, worker.seesAll) else null
                }
            } catch (e: ApiProblem) { throw e }
              catch (e: CancellationException) { throw e }
              catch (e: Exception) { log.warn("Passing over wish job {}: {}", next.id, e.plain()); null }
            if (taken != null) return taken
            passed += next.id
        }
    }

    /** Whether every wish of this job is fulfilled by what the server has. Asks for the album's editions only when it has something of that name. */
    private suspend fun arrived(job: Job): Boolean {
        val stamp = db.read { string("SELECT value FROM meta WHERE key='discover_scan_stamp'") } ?: return false
        for (wish in db.read { wishes(this, job.id) }) {
            val here = try { ctx.wishFulfilment.onServer(wish) } catch (_: UpstreamNotFound) { null } ?: continue
            val item = here.libraryItems.firstOrNull()
            if (here.status == "held" && item != null) ctx.wishlist.fulfil(wish.userId, wish.id, item, wish.revision, stamp, here)
        }
        return db.read { string("SELECT state FROM api_wish_job WHERE id=?", job.id) } in OVER
    }

    fun alive(asking: Worker, id: String): String = db.write {
        val job = mine(this, asking.live(ctx), id)
        if (job.state == "working") execute("UPDATE api_wish_job SET alive=? WHERE id=?", clock(), id)
        job.state
    }

    fun finish(asking: Worker, id: String, outcome: String, reference: String?, note: String?): String {
        if (outcome !in setOf("taken", "unavailable", "failed")) throw ApiProblem(400, "invalid-request", "outcome is taken, unavailable or failed")
        val state = db.write {
            val job = mine(this, asking.live(ctx), id)
            if (job.state != "working") return@write job.state
            val now = clock(); val failures = if (outcome == "failed") job.failures + 1 else 0
            val again = if (outcome == "failed") RETRY_AFTER.getOrNull(failures - 1) else null
            val state = when { outcome == "taken" -> "taken"; again != null -> "waiting"; else -> "unavailable" }
            val reported = when (state) { "taken" -> "requested"; "unavailable" -> "unavailable"; else -> null }
            execute("UPDATE api_wish_job SET state=?,reported=?,taken=?,reference=COALESCE(?,reference),note=?,failures=?,next_attempt=?,announced=0,updated=? WHERE id=?", state, reported, state == "taken", reference, note, failures, now + (again ?: 0), now, id) // of a taken job: when its worker last looked
            if (reported != null) wishes(this, id).forEach { ctx.wishlist.report(this, it, reported, note) }
            state
        }
        return state
    }

    /** An album this worker handed on that isn't here yet: when it last searched for it, and since when it says the same of it. */
    internal class HandedOn(val id: String, val mbid: String, val searched: Long, val since: Long)
    internal fun handedOn(worker: Worker): List<HandedOn> = db.read {
        query("SELECT id,mbid,next_attempt,updated FROM api_wish_job WHERE state IN ('taken','unavailable') AND taken=1 AND token=? ORDER BY created,id", worker.token) { HandedOn(it.string("id"), it.string("mbid"), it.long("next_attempt"), it.long("updated")) }
    }
    internal fun searchedAgain(worker: Worker, id: String) = db.write { execute("UPDATE api_wish_job SET next_attempt=? WHERE id=? AND token=?", clock(), id, worker.token) }

    /** What became of an album this token handed on. [noteGiven] tells an omitted note from a cleared one. */
    fun update(asking: Worker, id: String, state: String, note: String?, noteGiven: Boolean): JsonObject = db.write {
        if (state !in setOf("requested", "searching", "unavailable")) throw ApiProblem(400, "invalid-request", "state is requested, searching or unavailable")
        val worker = asking.live(ctx); val job = mine(this, worker, id)
        if (!job.taken || job.state !in setOf("taken", "unavailable")) throw ApiProblem(409, "wish-job-state", extra = j("state" to job.state))
        val text = if (noteGiven) note else job.note
        if (state != job.reported || text != job.note) {
            execute("UPDATE api_wish_job SET state=?,reported=?,note=?,updated=? WHERE id=?", if (state == "unavailable") "unavailable" else "taken", state, text, clock(), id)
            wishes(this, id).forEach { ctx.wishlist.report(this, it, state, text) }
        }
        json(this, single("SELECT * FROM api_wish_job WHERE id=?", id, map = ::job)!!, worker.seesAll)
    }

    fun get(asking: Worker, id: String): JsonObject = db.read {
        val worker = asking.live(ctx)
        json(this, single("SELECT * FROM api_wish_job WHERE id=?", id, map = ::job)?.takeIf { visible(worker, it) } ?: throw ApiProblem(404, "not-found"), worker.seesAll)
    }
    fun list(asking: Worker, state: String?): JsonObject = db.read {
        if (state != null && state !in STATES) throw ApiProblem(400, "invalid-request", "Unknown state")
        val worker = asking.live(ctx)
        val rows = if (state != null) query("SELECT * FROM api_wish_job WHERE state=? ORDER BY created DESC,id", state, map = ::job) else query("SELECT * FROM api_wish_job WHERE state NOT IN ('done','cancelled') ORDER BY created DESC,id", map = ::job)
        j("items" to rows.filter { visible(worker, it) }.take(500).mapNotNull { row ->
            try { json(this, row, worker.seesAll) } catch (e: Exception) { log.warn("Omitting unreadable wish job {}: {}", row.id, e.plain()); null }
        })
    }

    private fun visible(worker: Worker, job: Job) = worker.seesAll || job.token == worker.token || job.state in setOf("waiting", "working")
    private fun mine(s: Db.Session, worker: Worker, id: String): Job {
        val job = s.single("SELECT * FROM api_wish_job WHERE id=?", id, map = ::job)?.takeIf { visible(worker, it) } ?: throw ApiProblem(404, "not-found")
        if (!worker.seesAll && job.token != worker.token) throw ApiProblem(409, "wish-job-taken")
        return job
    }

    // ---- where requests go ---------------------------------------------------------------------------------------------

    fun delivery(): Delivery = db.read { delivery(this) }
    private fun delivery(s: Db.Session): Delivery = ctx.config.wishDelivery?.let { Delivery(it, ctx.config.wishApproval, true) }
        ?: s.single("SELECT target,approval FROM api_wish_delivery WHERE id=1") { Delivery(it.string("target"), it.bool("approval"), false) }!!
    fun deliveryJson(): JsonObject = db.read {
        val d = delivery(this)
        j("to" to d.to, "approval" to d.approval, "from" to if (d.fromStart) "start" else "settings", "waiting" to long("SELECT COUNT(*) FROM api_wish_order o JOIN wishlist_wish w ON w.id=o.wish_id WHERE o.approved=0 AND w.state<>'fulfilled'"))
    }
    fun setDelivery(to: String, approval: Boolean, includeEarlier: Boolean): JsonObject {
        if (to !in setOf(OFF, WORKER, LIDARR)) throw ApiProblem(400, "invalid-request", "to is off, worker or lidarr")
        db.write {
            if (delivery(this).fromStart) throw ApiProblem(409, "set-at-start")
            if (to == LIDARR && !ready(connection(this))) throw ApiProblem(409, "not-connected")
            val before = delivery(this).to
            execute("UPDATE api_wish_delivery SET target=?,approval=? WHERE id=1", to, approval)
            if (to == OFF) return@write
            // What lay here while nothing went out is earlier, whether or not it was once on its way.
            if (before == OFF) {
                execute("DELETE FROM api_wish_order WHERE wish_id IN (SELECT id FROM wishlist_wish WHERE state<>'fulfilled') AND (approved=0 OR job_id IS NULL OR job_id IN (SELECT id FROM api_wish_job WHERE state='waiting'))")
                settle(this)
            }
            // Nobody has to agree any more: what was waiting for that goes out.
            if (!approval) query("SELECT w.* FROM api_wish_order o JOIN wishlist_wish w ON w.id=o.wish_id WHERE o.approved=0 AND w.state<>'fulfilled' ORDER BY w.added", map = ctx.wishlist.store::row).forEach { letOut(this, it) }
            if (includeEarlier) query("SELECT * FROM wishlist_wish w WHERE state='wanted' AND NOT EXISTS(SELECT 1 FROM api_wish_order o WHERE o.wish_id=w.id) ORDER BY added", map = ctx.wishlist.store::row).forEach { wish ->
                val state = wished(this, wish); if (state != null) ctx.wishlist.report(this, wish, state.first, state.second) else if (approval) ctx.wishlist.touch(this, wish)
            }
            query("SELECT * FROM api_wish_job WHERE state='waiting' AND next_attempt<=?", clock(), map = ::job).forEach { announce(this, it.id) }
        }
        wake()
        return deliveryJson()
    }
    fun approve(wishId: String): Wish {
        val wish = db.write {
            val wish = single("SELECT * FROM wishlist_wish WHERE id=?", wishId, map = ctx.wishlist.store::row) ?: throw ApiProblem(404, "not-found")
            val order = single("SELECT approved FROM api_wish_order WHERE wish_id=?", wishId) { it.bool("approved") } ?: throw ApiProblem(409, "not-waiting")
            if (delivery(this).to == OFF) throw ApiProblem(409, "not-waiting")
            if (!order) letOut(this, wish)
            single("SELECT * FROM wishlist_wish WHERE id=?", wishId, map = ctx.wishlist.store::row)!!
        }
        wake()
        return wish
    }
    private fun letOut(s: Db.Session, wish: Wish) {
        val state = wished(s, wish, approved = true)
        if (state != null) ctx.wishlist.report(s, wish, state.first, state.second) else ctx.wishlist.touch(s, wish)
    }

    // ---- the connection to Lidarr --------------------------------------------------------------------------------------------

    fun connection(): Connection = db.read { connection(this) }
    private fun connection(s: Db.Session): Connection = s.single("SELECT * FROM api_wish_delivery WHERE id=1") { row ->
        val start = ctx.config.integrations.lidarr
        Connection(start?.url ?: row.stringOrNull("lidarr_url"), ctx.config.wishRootFolder ?: row.stringOrNull("root_folder"), ctx.config.wishQualityProfile ?: row.intOrNull("quality_profile"),
            ctx.config.wishMetadataProfile ?: row.intOrNull("metadata_profile"), if (start != null) start.key() else row.bytes("lidarr_key")?.let { sealed -> runCatching { vault.open(sealed) }.getOrNull() })
    }!!
    private fun ready(c: Connection) = c.url != null && c.hasKey && c.rootFolder != null && c.qualityProfile != null && c.metadataProfile != null
    fun connectionJson(): JsonObject = connection().let { c ->
        j("url" to c.url, "hasKey" to c.hasKey, "rootFolder" to c.rootFolder, "qualityProfile" to c.qualityProfile, "metadataProfile" to c.metadataProfile, "from" to if (ctx.config.integrations.lidarr != null) "start" else "settings")
    }
    /** The stored connection with [change] laid over it. The stored key goes only to the address it was entered for. */
    fun changed(change: ConnectionChange): Connection {
        val old = connection(); val url = change.url?.trim()?.trimEnd('/') ?: old.url
        url?.let { try { DiscoverSettings.validateBase(it) } catch (_: Exception) { throw ApiProblem(400, "invalid-request", "url is an HTTP(S) address without credentials, query or fragment") } }
        change.apiKey?.let { if (it.isEmpty() || it.any { c -> c.code !in 0x21..0x7e }) throw ApiProblem(400, "invalid-request", "apiKey has printable characters without spaces") }
        return Connection(url, change.rootFolder ?: old.rootFolder, change.qualityProfile ?: old.qualityProfile, change.metadataProfile ?: old.metadataProfile, change.apiKey ?: old.key().takeIf { url == old.url })
    }
    fun connect(change: ConnectionChange): JsonObject {
        val config = ctx.config
        if (config.integrations.lidarr != null && (change.url != null || change.apiKey != null) || config.wishRootFolder != null && change.rootFolder != null || config.wishQualityProfile != null && change.qualityProfile != null || config.wishMetadataProfile != null && change.metadataProfile != null) throw ApiProblem(409, "set-at-start")
        db.write {
            val next = changed(change); val start = config.integrations.lidarr != null
            execute("UPDATE api_wish_delivery SET lidarr_url=?,lidarr_key=?,root_folder=?,quality_profile=?,metadata_profile=? WHERE id=1", next.url.takeIf { !start }, next.key()?.takeIf { !start }?.let(vault::seal), next.rootFolder, next.qualityProfile, next.metadataProfile)
        }
        wake()
        return connectionJson()
    }
    fun disconnect() {
        if (ctx.config.integrations.lidarr != null) throw ApiProblem(409, "set-at-start")
        db.write { execute("UPDATE api_wish_delivery SET lidarr_url=NULL,lidarr_key=NULL,root_folder=NULL,quality_profile=NULL,metadata_profile=NULL,target=CASE target WHEN 'lidarr' THEN 'off' ELSE target END WHERE id=1") }
    }
    class ConnectionChange(val url: String? = null, val apiKey: String? = null, val rootFolder: String? = null, val qualityProfile: Int? = null, val metadataProfile: Int? = null) {
        override fun toString() = "ConnectionChange"
    }

    // ---- rows ----------------------------------------------------------------------------------------------------------------

    private fun announce(s: Db.Session, id: String) { s.execute("UPDATE api_wish_job SET announced=1 WHERE id=?", id); news.set(true); publish(s, id, "waiting") }
    /** Only for workers outside; the server's own is woken after the commit. */
    private fun publish(s: Db.Session, id: String, state: String) { 
        if (delivery(s).to != WORKER) return
        ctx.apiEvents.publish(null, "wishJob", j("id" to id, "state" to state), setOf(SCOPE))
        if (state == "waiting") ctx.apiEvents.publish(null, "wishJob.waiting", j("id" to id, "state" to state), setOf(SCOPE))
    }
    private fun wishes(s: Db.Session, job: String): List<Wish> = s.query("SELECT w.* FROM api_wish_order o JOIN wishlist_wish w ON w.id=o.wish_id WHERE o.job_id=? AND w.state<>'fulfilled' ORDER BY w.added,w.id", job, map = ctx.wishlist.store::row)
    private fun job(r: Db.Row) = Job(r.string("id"), r.string("mbid"), r.string("title"), r.stringOrNull("artist"), r.stringOrNull("artist_mbid"), r.intOrNull("year"), r.string("state"), r.stringOrNull("reported"),
        r.stringOrNull("worker_id")?.let { it to r.string("worker_name") }, r.stringOrNull("token"), r.bool("taken"), r.stringOrNull("reference"), r.stringOrNull("note"), r.int("failures"), r.long("created"), r.long("updated"))
    private fun json(s: Db.Session, job: Job, all: Boolean): JsonObject {
        val asked = wishes(s, job.id)
        val song = if (asked.any { it.kind == DiscoverKind.Album }) null else asked.firstOrNull { it.kind == DiscoverKind.Song }
        val album = j("musicbrainzReleaseGroupId" to job.mbid, "title" to job.title, "artist" to job.artist, "musicbrainzArtistId" to job.artistMbid, "year" to job.year).filterValues { it != JsonNull }
        val songJson = song?.let { JsonObject(j("musicbrainzRecordingId" to it.externalIds[DiscoverKind.Song.registryKey], "title" to it.snapshot.title).filterValues { v -> v != JsonNull }) }
        val fields = j("id" to job.id, "state" to job.state, "album" to JsonObject(album), "song" to songJson,
            "reference" to job.reference, "note" to job.note, "createdAt" to iso(job.created), "updatedAt" to iso(job.updated), "aliveEverySeconds" to ALIVE_EVERY)
        return if (all) JsonObject(fields + j("worker" to job.worker?.let { j("id" to it.first, "name" to it.second) })) else fields
    }

    companion object {
        const val SCOPE = "wish:fulfil"
        const val OFF = "off"
        const val WORKER = "worker"
        const val LIDARR = "lidarr"
        const val ALIVE_EVERY = 60
        const val SILENT_AFTER = 180_000L
        private const val TIDY_EVERY = 30_000L
        private const val LOOK_AGAIN = 7 * DiscoverCache.DAY
        private val RETRY_AFTER = listOf(1L, 5L, 30L, 120L).map { it * 60_000 }
        private val STATES = setOf("waiting", "working", "taken", "unavailable", "cancelled", "done")
        private val OVER = setOf("cancelled", "done")
        /** Nobody waits for it any more. */
        private const val DESERTED = "j.state NOT IN ('cancelled','done') AND NOT EXISTS(SELECT 1 FROM api_wish_order o JOIN wishlist_wish w ON w.id=o.wish_id WHERE o.job_id=j.id AND w.state<>'fulfilled')"
    }
}
