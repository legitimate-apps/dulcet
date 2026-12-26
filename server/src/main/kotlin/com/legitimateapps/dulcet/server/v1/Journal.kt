package com.legitimateapps.dulcet.server.v1

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.db.Db
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Ordered, transactionally written changes, with continuity evidence kept outside SQLite. */
class Journal(private val db: Db, dataFolder: Path) {
    private val marker: Path
    private val key: ByteArray
    @Volatile var instanceId: String
        private set
    @Volatile var serverId: String
        private set
    @Volatile var retentionMillis: Long = DEFAULT_RETENTION
        set(value) { require(value >= 0) { "Retention cannot be negative" }; field = value }
    private val databaseBinding: String
    private var lastProof: String? = null
    private var visibilityHead = 0L

    init {
        Files.createDirectories(dataFolder)
        marker = dataFolder.resolve("api-timeline")
        val keyFile = dataFolder.resolve("api-cursor-key")
        if (!Files.exists(keyFile)) durableWrite(keyFile, ByteArray(32).also { SecureRandom().nextBytes(it) })
        key = Files.readAllBytes(keyFile)
        require(key.size == 32) { "Invalid API cursor signing key" }
        installVisibility()
        rebuildOvergrown()
        // On every start: one cut off after the rebuild still gives the space back on the next, and a
        // disk with no room for it costs only the space.
        runCatching { db.releaseUnusedSpace() }.onFailure { log.warn("could not shrink the database file: {}", it.plain()) }
        val (identity, existed) = db.write {
            string("SELECT value FROM meta WHERE key='api_database_id'")?.let { it to true }
                ?: UUID.randomUUID().toString().also { execute("INSERT INTO meta VALUES('api_database_id',?)", it) } to false
        }
        // A copied database or data directory cannot assert continuity on a different filesystem object.
        val location = db.file.let { "${it.toRealPath()}|${Files.readAttributes(it, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()}" }
        databaseBinding = hash("$identity|$location|${dataFolder.toRealPath()}")
        val saved = if (Files.exists(marker)) Files.readString(marker).split('\n') else emptyList()
        instanceId = db.read {
            val continuous = saved.size >= 4 && saved[1] == databaseBinding &&
                "${saved[2]}\n${saved[3]}".let { it == position(this) || it == string("SELECT value FROM meta WHERE key='$OPENED'") }
            (if (continuous) saved[0] else UUID.randomUUID().toString()).also { saveMarker(this, it) }
        }
        // Devices remember this id across moves; api-timeline stays bound to the disk for sync cursors.
        serverId = db.write {
            string("SELECT value FROM meta WHERE key='api_server_id'") ?: run {
                val inherited = saved.firstOrNull()?.takeIf { existed && saved.size >= 4 && runCatching { UUID.fromString(it) }.isSuccess }
                (inherited ?: instanceId).also { execute("INSERT INTO meta VALUES('api_server_id',?)", it) }
            }
        }
        // The first commit below, prune()'s, takes the remembered position away together with writing the
        // file: taken away earlier, a hard stop in between would look like another database.
        // Persist the next committed head before committing SQLite. A crash between these two steps
        // leaves an unprovable timeline and therefore rotates the instance rather than accepting it.
        db.beforeCommit {
            val previousHead = recordVisibility(it)
            if (retentionMillis != DEFAULT_RETENTION) prune(it, System.currentTimeMillis())
            // After pruning, so that a row past the retention time still moves the floor.
            if (previousHead != null) dropSuperseded(it, previousHead)
            it.execute("DELETE FROM meta WHERE key='$OPENED'")
            saveMarker(it, instanceId)
        }
        prune()
    }

    fun head(): Long = db.read { head(this) }
    /** A restore starts a new timeline even when its restored journal happens to have the same head. */
    fun rotateInstance() = db.exclusive {
        db.read {
            val next = UUID.randomUUID().toString()
            saveMarker(this, next)
            instanceId = next
            string("SELECT value FROM meta WHERE key='api_server_id'")?.let { serverId = it }
        }
    }
    fun visibilityEpoch(): Long = db.read { string("SELECT value FROM meta WHERE key='api_visibility_epoch'")?.toLongOrNull() ?: 0L }
    /** The last position too old to go on from, whether or not [prune] has been by to delete what is before it. */
    fun floor(): Long = db.read { floor(this, System.currentTimeMillis()) }
    fun revision(type: String, id: String, userId: String? = null): String = db.read {
        "r_${instanceId}_${long("SELECT COALESCE(MAX(seq),0) FROM api_revision WHERE type=? AND id=? AND (user_id=? OR type='playlist')", type, id, userId ?: "")}" + if(type=="wish") "_v${visibilityEpoch()}" else ""
    }

    fun cursor(userId: String, types: String, position: Long = head()): String {
        val payload = listOf(instanceId, userId, canonicalTypes(types), position.toString(), visibilityEpoch().toString()).joinToString("\n")
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(payload.toByteArray())
        return "sc_$encoded.${sign(encoded)}"
    }

    class CursorException(val expired: Boolean, message: String) : IllegalArgumentException(message)
    fun decodeCursor(userId: String, types: String, cursor: String): Long {
        val pieces = cursor.removePrefix("sc_").split('.')
        if (!cursor.startsWith("sc_") || pieces.size != 2) throw CursorException(false, "Invalid sync cursor")
        val fields = runCatching { String(Base64.getUrlDecoder().decode(pieces[0])).split('\n') }.getOrNull()
            ?: throw CursorException(false, "Invalid sync cursor")
        if (fields.size != 5) throw CursorException(false, "Invalid sync cursor")
        if (fields[0] != instanceId) throw CursorException(true, "Sync cursor belongs to another timeline")
        // Another server has a different signing key. Classify its timeline as expired, while
        // accepting no position or local cursor until this server's MAC has been checked.
        if (!MessageDigest.isEqual(sign(pieces[0]).toByteArray(), pieces[1].toByteArray())) throw CursorException(false, "Invalid sync cursor")
        if (fields[4].toLongOrNull() != visibilityEpoch()) throw CursorException(true, "Visibility changed since this cursor")
        if (fields[1] != userId || fields[2] != canonicalTypes(types)) throw CursorException(false, "Sync cursor does not match this user or type filter")
        val position = fields[3].toLongOrNull() ?: throw CursorException(false, "Invalid sync cursor")
        if (position < floor() || position > head()) throw CursorException(true, "Sync cursor is outside retained history")
        return position
    }

    /** Return a filter only after the complete cursor has passed MAC, owner and timeline checks. */
    fun boundTypes(userId:String,cursor:String):String {
        val fields=runCatching { String(Base64.getUrlDecoder().decode(cursor.removePrefix("sc_").substringBefore('.'))).split('\n') }.getOrNull()
            ?: throw CursorException(false,"Invalid sync cursor")
        if(fields.size!=5)throw CursorException(false,"Invalid sync cursor")
        decodeCursor(userId,fields[2],cursor)
        return canonicalTypes(fields[2])
    }

    fun prune(now: Long = System.currentTimeMillis()) = db.write { prune(this, now) }

    /** The last known source membership survives catalog deletion, including deleted joins. */
    private val liveVisibility: String get() = """
        SELECT 'track' AS type,id,CAST(folder_id AS TEXT) AS source_id FROM track
        UNION SELECT 'album',album_id,CAST(folder_id AS TEXT) FROM track
        UNION SELECT 'artist',artist_id,CAST(folder_id AS TEXT) FROM track
        UNION SELECT 'artist',album_artist_id,CAST(folder_id AS TEXT) FROM track
        UNION SELECT 'artist',a.artist_id,CAST(t.folder_id AS TEXT) FROM track_artist a JOIN track t ON t.id=a.track_id
        UNION SELECT 'artist',a.artist_id,CAST(t.folder_id AS TEXT) FROM album_artist a JOIN track t ON t.album_id=a.album_id
        UNION SELECT 'genre',i.id,CAST(t.folder_id AS TEXT) FROM track_genre g JOIN track t ON t.id=g.track_id JOIN api_group_identity i ON i.type='genre' AND i.key=g.genre
        UNION SELECT 'source',CAST(id AS TEXT),CAST(id AS TEXT) FROM music_folder
    """.trimIndent()

    private fun installVisibility() = db.write {
        val fresh = long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_journal_visibility'") == 0L
        execute("CREATE TABLE IF NOT EXISTS api_catalog_visibility(type TEXT NOT NULL,id TEXT NOT NULL,source_id TEXT NOT NULL,PRIMARY KEY(type,id,source_id))")
        execute("CREATE TABLE IF NOT EXISTS api_journal_visibility(seq INTEGER PRIMARY KEY REFERENCES api_journal(seq) ON DELETE CASCADE,source_ids TEXT NOT NULL)")
        if (fresh) {
            execute("INSERT OR IGNORE INTO api_catalog_visibility $liveVisibility")
            // Historical deleted entities have no provable membership. Existing cursors must restart;
            // never reconstruct a deleted item's sources from another item or from present policy.
            if (long("SELECT COUNT(*) FROM api_journal WHERE op='delete' AND type IN ('track','album','artist','genre','source')") > 0L)
                execute("INSERT INTO meta(key,value) VALUES('api_visibility_epoch','1') ON CONFLICT(key) DO UPDATE SET value=CAST(CAST(value AS INTEGER)+1 AS TEXT)")
        }
        val capture = mapOf(
            "track" to """VALUES('track',OLD.id,CAST(OLD.folder_id AS TEXT)),('album',OLD.album_id,CAST(OLD.folder_id AS TEXT)),('artist',OLD.artist_id,CAST(OLD.folder_id AS TEXT)),('artist',OLD.album_artist_id,CAST(OLD.folder_id AS TEXT))""",
            "track_artist" to "SELECT 'artist',OLD.artist_id,CAST(folder_id AS TEXT) FROM track WHERE id=OLD.track_id",
            "album_artist" to "SELECT 'artist',OLD.artist_id,CAST(folder_id AS TEXT) FROM track WHERE album_id=OLD.album_id",
            "track_genre" to "SELECT 'genre',i.id,CAST(t.folder_id AS TEXT) FROM track t JOIN api_group_identity i ON i.type='genre' AND i.key=OLD.genre WHERE t.id=OLD.track_id",
        )
        for ((table, sources) in capture) {
            // BEFORE is essential: the scanner removes joins before their parent catalog rows.
            execute("CREATE TRIGGER IF NOT EXISTS api_capture_${table}_visibility BEFORE DELETE ON $table BEGIN INSERT OR IGNORE INTO api_catalog_visibility $sources; END")
        }
        execute("CREATE TRIGGER IF NOT EXISTS api_track_source_visibility BEFORE UPDATE OF folder_id ON track WHEN OLD.folder_id<>NEW.folder_id BEGIN INSERT INTO meta(key,value) VALUES('api_visibility_epoch','1') ON CONFLICT(key) DO UPDATE SET value=CAST(CAST(value AS INTEGER)+1 AS TEXT); END")
        visibilityHead = head(this)
        // Only sources are intrinsically identifiable in historical rows. All other unprovable
        // tombstones remain absent and cause the affected feed read to expire its cursor.
        execute("INSERT OR IGNORE INTO api_journal_visibility SELECT seq,json_array(id) FROM api_journal WHERE type='source'")
    }

    /**
     * Keeps the newest row of each entity, which is all any reader takes: a change feed skips a
     * row with a later one for the same entity, and `api_revision` holds each entity's last number.
     * A server that kept every row for the whole retention time had 39.5 million of them for
     * 40,000 songs, 8 GB on disk (OBSERVED 2026-12-22). The rows are copied out and the tables
     * made again, because deleting that many one by one takes hours. Cursors stay good: no
     * number, stamp or position changes.
     */
    private fun rebuildOvergrown(): Unit = db.write {
        val entities = long("SELECT COUNT(*) FROM api_revision")
        val most = OVERGROWN_ROWS + 4 * entities
        if (long("SELECT COUNT(*) FROM (SELECT 1 FROM api_journal LIMIT ?)", most) < most) return@write
        val tables = "tbl_name IN ('api_journal','api_journal_visibility') AND sql IS NOT NULL"
        val definitions = query("SELECT type,sql FROM sqlite_master WHERE $tables ORDER BY name") { it.string("type") to it.string("sql") }
        val last = long("SELECT seq FROM sqlite_sequence WHERE name='api_journal'")
        execute("""CREATE TEMP TABLE journal_kept AS SELECT j.*,v.source_ids AS visibility
            FROM (SELECT DISTINCT seq FROM api_revision) newest CROSS JOIN api_journal j ON j.seq=newest.seq
            LEFT JOIN api_journal_visibility v ON v.seq=j.seq""")
        execute("DROP TABLE api_journal_visibility")
        execute("DROP TABLE api_journal")
        definitions.filter { it.first == "table" }.forEach { execute(it.second) }
        val columns = "seq,type,id,user_id,op,at,reason,replaced_by,stamp"
        execute("INSERT INTO api_journal($columns) SELECT $columns FROM journal_kept ORDER BY seq")
        execute("INSERT INTO api_journal_visibility(seq,source_ids) SELECT seq,visibility FROM journal_kept WHERE visibility IS NOT NULL ORDER BY seq")
        // The indexes and triggers last, so that copying a row back is not taken for a change.
        definitions.filter { it.first != "table" }.forEach { execute(it.second) }
        execute("UPDATE sqlite_sequence SET seq=? WHERE name='api_journal'", last)
        execute("DROP TABLE temp.journal_kept")
    }

    /** Answers the head before this commit when the commit changed the catalog, otherwise null. */
    private fun recordVisibility(session: Db.Session): Long? = with(session) {
        val recorded = string("SELECT value FROM meta WHERE key='api_visibility_head'")?.toLongOrNull() ?: visibilityHead
        val nextHead = head(this)
        // Most metadata/cache commits append no journal rows. When there is a tail, seek by
        // sequence: the entity index starts with type and otherwise scans retained history.
        if (nextHead <= recorded) return null
        // An entity-free tail is fully accounted for too. Keep this watermark in the same
        // transaction as the visibility work below, so any later failure rolls both back.
        execute("INSERT INTO meta(key,value) VALUES('api_visibility_head',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",nextHead.toString())
        // Measurement writes preserve folder membership. Keep ordinary track revisions,
        // tombstone evidence and incremental cursors without reconciling unrelated entities.
        // A gap before the batch still requires the normal reconciliation below.
        if (measurementHead == recorded) {
            execute("""INSERT INTO api_journal_visibility(seq,source_ids)
                SELECT j.seq,json_array(CAST(t.folder_id AS TEXT))
                FROM api_journal j NOT INDEXED CROSS JOIN track t ON t.id=j.id
                WHERE j.seq>? AND j.type='track' AND j.op='upsert'""", recorded)
            return recorded
        }
        if (long("SELECT COUNT(*) FROM api_journal NOT INDEXED WHERE seq>? AND type IN ($CATALOG_TYPES)",recorded) == 0L) return null
        val only = onlySource()
        if (only != null) { recordOneSource(this, recorded, only); return recorded }
        execute("CREATE TEMP TABLE IF NOT EXISTS api_live_visibility(type TEXT NOT NULL,id TEXT NOT NULL,source_id TEXT NOT NULL,PRIMARY KEY(type,id,source_id))")
        execute("DELETE FROM api_live_visibility")
        execute("INSERT OR IGNORE INTO api_live_visibility $liveVisibility")
        // A still-live entity changing its source membership changes visibility. Restart feeds
        // rather than silently dropping a previously cached entity or exposing its later source.
        if (long("""SELECT COUNT(*) FROM api_catalog_visibility old
            WHERE EXISTS(SELECT 1 FROM api_live_visibility live WHERE live.type=old.type AND live.id=old.id)
            AND NOT EXISTS(SELECT 1 FROM api_live_visibility live WHERE live.type=old.type AND live.id=old.id AND live.source_id=old.source_id)""") > 0L)
            execute("INSERT INTO meta(key,value) VALUES('api_visibility_epoch','1') ON CONFLICT(key) DO UPDATE SET value=CAST(CAST(value AS INTEGER)+1 AS TEXT)")
        execute("DELETE FROM api_catalog_visibility WHERE EXISTS(SELECT 1 FROM api_live_visibility live WHERE live.type=api_catalog_visibility.type AND live.id=api_catalog_visibility.id)")
        execute("INSERT OR IGNORE INTO api_catalog_visibility SELECT * FROM api_live_visibility")
        execute("""INSERT OR IGNORE INTO api_journal_visibility(seq,source_ids)
            SELECT j.seq,(SELECT json_group_array(source_id) FROM api_catalog_visibility v WHERE v.type=j.type AND v.id=j.id)
            FROM api_journal j NOT INDEXED WHERE j.seq>? AND j.type IN ('track','album','artist','genre','source')
            AND EXISTS(SELECT 1 FROM api_catalog_visibility v WHERE v.type=j.type AND v.id=j.id)""",recorded)
        execute("INSERT OR IGNORE INTO api_journal_visibility SELECT seq,json_array(id) FROM api_journal NOT INDEXED WHERE seq>? AND type='source'",recorded)
        return recorded
    }

    /** The music folder every song is in and every recorded entity was in, or null when there are several or none. */
    private fun Db.Session.onlySource(): String? {
        val first = string("SELECT CAST(MIN(folder_id) AS TEXT) FROM track") ?: return null
        if (string("SELECT CAST(MAX(folder_id) AS TEXT) FROM track") != first) return null
        return first.takeIf { long("SELECT EXISTS(SELECT 1 FROM api_catalog_visibility WHERE source_id<>? AND type<>'source')", it) == 0L }
    }

    /**
     * With one music folder no entity can lose a source and stay, so only what the new rows are about
     * can add a membership: reading the whole catalog for it held every other writer for seconds.
     */
    private fun recordOneSource(session: Db.Session, recorded: Long, source: String) = with(session) {
        execute("INSERT OR IGNORE INTO api_catalog_visibility SELECT 'source',CAST(id AS TEXT),CAST(id AS TEXT) FROM music_folder")
        for ((type, live) in listOf(
            "track" to "SELECT 1 FROM track WHERE id=j.id",
            "album" to "SELECT 1 FROM track WHERE album_id=j.id",
            "artist" to "SELECT 1 FROM track_artist a JOIN track t ON t.id=a.track_id WHERE a.artist_id=j.id",
            "genre" to "SELECT 1 FROM api_group_identity i JOIN track_genre g ON g.genre=i.key JOIN track t ON t.id=g.track_id WHERE i.type='genre' AND i.id=j.id",
        )) execute("""INSERT OR IGNORE INTO api_catalog_visibility(type,id,source_id)
            SELECT '$type',j.id,? FROM (SELECT DISTINCT id FROM api_journal NOT INDEXED WHERE seq>? AND type='$type') j WHERE EXISTS($live)""", source, recorded)
        // Credits and genres of the songs that changed: a composer, for one, has no row of its own to be journalled.
        val songs = "(SELECT DISTINCT id FROM api_journal NOT INDEXED WHERE seq>? AND type='track') j CROSS JOIN"
        execute("INSERT OR IGNORE INTO api_catalog_visibility SELECT 'artist',a.artist_id,? FROM $songs track_artist a ON a.track_id=j.id JOIN track t ON t.id=j.id", source, recorded)
        execute("INSERT OR IGNORE INTO api_catalog_visibility SELECT 'artist',t.artist_id,? FROM $songs track t ON t.id=j.id", source, recorded)
        execute("INSERT OR IGNORE INTO api_catalog_visibility SELECT 'artist',t.album_artist_id,? FROM $songs track t ON t.id=j.id", source, recorded)
        execute("INSERT OR IGNORE INTO api_catalog_visibility SELECT 'genre',i.id,? FROM $songs track_genre g ON g.track_id=j.id JOIN api_group_identity i ON i.type='genre' AND i.key=g.genre", source, recorded)
        execute("""INSERT OR IGNORE INTO api_journal_visibility(seq,source_ids)
            SELECT j.seq,json_array(v.source_id) FROM api_journal j NOT INDEXED CROSS JOIN api_catalog_visibility v ON v.type=j.type AND v.id=j.id
            WHERE j.seq>? AND j.type IN ('track','album','artist','genre')""", recorded)
        execute("INSERT OR IGNORE INTO api_journal_visibility SELECT seq,json_array(id) FROM api_journal NOT INDEXED WHERE seq>? AND type='source'", recorded)
    }

    /**
     * An entity that changed again no longer needs its earlier row; a scan can change them all. Each
     * entity once: every song a scan writes adds a row for its music folder too, and matching all of
     * those with all the earlier ones held the database for minutes.
     */
    private fun dropSuperseded(session: Db.Session, recorded: Long) = session.execute(
        """DELETE FROM api_journal WHERE seq IN (SELECT old.seq
            FROM (SELECT DISTINCT type,id,user_id FROM api_journal NOT INDEXED WHERE seq>? AND type IN ($CATALOG_TYPES)) changed
            CROSS JOIN api_journal old ON old.type=changed.type AND old.id=changed.id AND old.user_id IS changed.user_id AND old.seq<=?)""", recorded, recorded)

    private fun floor(session: Db.Session, now: Long): Long = with(session) {
        val cutoff = if (retentionMillis > 0 && now < Long.MIN_VALUE + retentionMillis) Long.MIN_VALUE else now - retentionMillis
        val removed = long("SELECT COALESCE(MAX(seq),0) FROM api_journal WHERE seq < COALESCE((SELECT MIN(seq) FROM api_journal WHERE at >= ?),9223372036854775807)", cutoff)
        maxOf(removed, string("SELECT value FROM meta WHERE key='api_journal_floor'")?.toLongOrNull() ?: 0L)
    }

    private fun prune(session: Db.Session, now: Long) = with(session) {
        val floor = floor(this, now)
        execute("INSERT INTO meta(key,value) VALUES('api_journal_floor',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", floor.toString())
        execute("DELETE FROM api_journal WHERE seq <= ?", floor)
        execute("DELETE FROM api_journal_visibility WHERE seq <= ?", floor)
    }

    private fun saveMarker(s: Db.Session, instance: String) {
        val proof="$instance\n$databaseBinding\n${position(s)}\n"
        if(proof != lastProof) { durableWrite(marker,proof.toByteArray()); lastProof=proof }
    }
    private fun sign(payload: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(payload.toByteArray()) })
    private fun canonicalTypes(types: String): String = types.split(',').filter(String::isNotEmpty).distinct().sorted().joinToString(",")
    private fun hash(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun durableWrite(path: Path, bytes: ByteArray) {
        val temporary = Files.createTempFile(path.parent, ".api-", ".tmp")
        try {
            FileChannel.open(temporary, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            FileChannel.open(path.parent, StandardOpenOption.READ).use { it.force(true) }
        } finally { Files.deleteIfExists(temporary) }
    }

    companion object {
        private val log = LoggerFactory.getLogger(Journal::class.java)
        private const val DEFAULT_RETENTION = 90L * 24 * 60 * 60 * 1000
        private const val CATALOG_TYPES = "'track','album','artist','genre','source'"
        private const val OVERGROWN_ROWS = 100_000L
        private const val OPENED = "api_journal_opened"

        /**
         * Where the journal stood when the database was opened, kept with whatever an update then writes to it before
         * there is a [Journal] to move the marker along. Without it an update would give the server a new
         * [instanceId], and every device that knows the server would take it for another one.
         */
        internal fun rememberOpened(s: Db.Session) = with(s) {
            if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('api_journal','meta')") == 2L)
                execute("INSERT OR IGNORE INTO meta(key,value) VALUES('$OPENED',?)", position(this))
        }

        /** Records the pre-write position inside the transaction when `api-timeline` matches it, without touching the file. */
        internal fun rememberExternalWrite(s: Db.Session, dataFolder: Path) = with(s) {
            val marker = dataFolder.resolve("api-timeline")
            if (!Files.exists(marker) || long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name IN ('api_journal','meta')") != 2L) return@with
            val saved = runCatching { Files.readString(marker).split('\n') }.getOrNull() ?: return@with
            val current = position(this)
            if (saved.size >= 4 && "${saved[2]}\n${saved[3]}" == current)
                execute("INSERT OR REPLACE INTO meta(key,value) VALUES('$OPENED',?)", current)
        }

        private fun position(s: Db.Session) = "${head(s)}\n${stamp(s)}"
        private fun head(s: Db.Session): Long = maxOf(s.long("SELECT COALESCE(MAX(seq),0) FROM api_journal"), s.long("SELECT COALESCE(MAX(seq),0) FROM sqlite_sequence WHERE name='api_journal'"))
        private fun stamp(s: Db.Session): String = s.string("SELECT value FROM meta WHERE key='api_journal_stamp'") ?: "empty:${head(s)}"
    }
}
