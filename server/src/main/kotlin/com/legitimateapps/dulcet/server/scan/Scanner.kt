package com.legitimateapps.dulcet.server.scan

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.UNKNOWN_ALBUM
import com.legitimateapps.dulcet.server.UNKNOWN_ARTIST
import com.legitimateapps.dulcet.server.VARIOUS_ARTISTS
import com.legitimateapps.dulcet.server.api.markLibraryChanged
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.media.artworkFileIdentity
import com.legitimateapps.dulcet.server.media.trackFileIdentity
import com.legitimateapps.dulcet.server.catalogSortKey
import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.sortName
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.text.Normalizer
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.isDirectory
import kotlin.io.path.name

data class ScanDelta(val scanId:String,val trackIds:Set<String>,val albumIds:Set<String>,val artistIds:Set<String>)

data class ScanResult(val added: Int, val updated: Int, val removed: Int, val unchanged: Int, val failed: Int, val refused: String? = null)

/**
 * Walks the music folder and keeps the catalog in step with it. A file is probed only when it is
 * new or its metadata identity changed; a vanished file's row goes. Albums and artists are
 * then regrouped from the tracks, which is cheap and keeps grouping rules in one place.
 */
class Scanner(
    private val db: Db,
    private val musicFolder: Path,
    private val probe: Probe,
    private val clock: () -> Long = System::currentTimeMillis,
    private val atmosFolder: Path? = null,
    private val afterLyricsScan: () -> Unit = {},
    private val afterCatalogCommit:(ScanDelta)->Unit = {},
    private val rehearsedChanges: Int = REHEARSED_CHANGES,
    private val firstPart: Int = FIRST_PART,
    /** The drive a folder is on, asked for each folder just before it is listed. */
    private val deviceOf: (Path) -> Any? = { MissingSongs.deviceOf(it) },
) {
    init { db.write { execute("CREATE TABLE IF NOT EXISTS track_file_identity_v2(path TEXT PRIMARY KEY,identity TEXT NOT NULL)"); execute("DROP TABLE IF EXISTS track_file_identity_v1"); execute("CREATE TABLE IF NOT EXISTS wishlist_scan_pending(id TEXT PRIMARY KEY,scan_id TEXT NOT NULL,track_ids TEXT NOT NULL,album_ids TEXT NOT NULL,artist_ids TEXT NOT NULL,next_attempt INTEGER NOT NULL DEFAULT 0)"); execute("CREATE TABLE IF NOT EXISTS track_vanished_v1(id TEXT PRIMARY KEY,path TEXT NOT NULL,title TEXT NOT NULL,artist TEXT NOT NULL,album TEXT NOT NULL,album_id TEXT NOT NULL,mbz_album_id TEXT,track_no INTEGER,disc_no INTEGER,duration REAL NOT NULL,created INTEGER NOT NULL,gone INTEGER NOT NULL)")
        execute("CREATE INDEX IF NOT EXISTS track_folder_album ON track(folder_id,parent_dir,album)")
        execute("CREATE TABLE IF NOT EXISTS track_album_credit(track_id TEXT PRIMARY KEY REFERENCES track(id) ON DELETE CASCADE,inherited INTEGER NOT NULL)")
        // Only the stamp that predates the new cache names can vouch for an old conversion.
        if ("legacy_cache" !in query("PRAGMA table_info(track_file_identity_v2)") { it.string("name") })
            execute("ALTER TABLE track_file_identity_v2 ADD COLUMN legacy_cache INTEGER NOT NULL DEFAULT 1")
        execute("""CREATE TRIGGER IF NOT EXISTS track_cache_changed AFTER UPDATE OF identity ON track_file_identity_v2
            WHEN OLD.identity<>NEW.identity AND NEW.legacy_cache=1 BEGIN
            UPDATE track_file_identity_v2 SET legacy_cache=0 WHERE path=NEW.path; END""")
        // Issuance order must outlive journal retention and cannot be inferred from UUID order.
        execute("CREATE TABLE IF NOT EXISTS api_album_issued (ordinal INTEGER PRIMARY KEY AUTOINCREMENT,id TEXT NOT NULL UNIQUE)")
        execute("CREATE TABLE IF NOT EXISTS track_overlap_v1(path TEXT PRIMARY KEY,original TEXT NOT NULL,stamp TEXT NOT NULL,scans INTEGER NOT NULL)")
        execute("CREATE TABLE IF NOT EXISTS track_unreadable_v1(path TEXT PRIMARY KEY,identity TEXT NOT NULL,failures INTEGER NOT NULL,due INTEGER NOT NULL)")
    } }
    private val log = LoggerFactory.getLogger(Scanner::class.java)
    private val running = AtomicBoolean(false)
    private val progress = AtomicInteger(0)
    private val lifecycle = Any()
    private var rescanForce: Boolean? = null
    private var active: Run? = null

    /** One scan operation, including any rescan requested by the legacy scanner interface. */
    data class Run(val id:String,val startedAt:Long,val force:Boolean,val completion:java.util.concurrent.CompletableFuture<ScanResult>)

    @Volatile internal var lastScanReadable: Boolean? = null
        private set
    val isScanning: Boolean get() = running.get()
    val scannedCount: Int get() = progress.get()
    fun currentRun():Run? = synchronized(lifecycle) { active }

    /** Join the actual scanner operation, regardless of which interface started it. */
    fun startOrJoin(force:Boolean=true,launch:(() -> Unit) -> Unit):Run {
        val (run,created)=reserve(force,false)
        if(created) {
            try { launch {
                try { executeRun(run) }
                catch (_:Exception) { /* The asynchronous caller receives failure through completion. */ }
            } }
            catch(error:Throwable) { finish(run,null,error); throw error }
        }
        return run
    }

    /**
     * The legacy synchronous interface retains its behavior: a concurrent call requests a rescan
     * and returns null. API callers instead use [startOrJoin], which joins without another scan.
     */
    fun scan(force: Boolean = true): ScanResult? {
        val (run,created)=reserve(force,true)
        return if(created) executeRun(run) else null
    }

    private fun reserve(force:Boolean,rescan:Boolean):Pair<Run,Boolean> = synchronized(lifecycle) {
        active?.let { if(rescan) rescanForce=force || rescanForce==true; return@synchronized it to false }
        val run=Run(java.util.UUID.randomUUID().toString(),clock(),force,java.util.concurrent.CompletableFuture())
        rescanForce=null
        active=run
        lastScanReadable=false
        running.set(true)
        run to true
    }

    private fun executeRun(run:Run):ScanResult {
        try {
            var force = run.force
            while(true) {
                val result=try { scanInParts(force) } catch (error:java.io.IOException) {
                    log.warn("scan refused: music folder could not be read ({}); catalog retained", error.javaClass.simpleName)
                    ScanResult(0,0,0,0,1,"Music folder could not be read; catalog retained")
                }
                val repeat=synchronized(lifecycle) {
                    if(rescanForce != null) { force=rescanForce!!; rescanForce=null; true }
                    else {
                        lastScanReadable=result.refused==null && result.failed==0
                        active=null; running.set(false); false
                    }
                }
                if(!repeat) { run.completion.complete(result); return result }
            }
        } catch(error:Throwable) { finish(run,null,error); throw error }
    }

    /** Release a new reservation if the transaction recording it failed before launch. */
    internal fun cancelReservation(run: Run, cause: Throwable) = finish(run, null, cause)

    private fun finish(run:Run,result:ScanResult?,error:Throwable?) {
        synchronized(lifecycle) {
            if(active === run) { active=null; running.set(false); rescanForce=null }
        }
        if(error!=null) run.completion.completeExceptionally(error) else run.completion.complete(result!!)
    }

    /**
     * A first import is shown in parts: reading a large library takes hours, and until something is written nobody can
     * play anything. Each part is twice the one before, up to what is [rehearsed]; a stop loses no more than one part.
     * More new songs at once than can be [rehearsed] come in parts later on too.
     */
    private fun scanInParts(force: Boolean): ScanResult {
        progress.set(0)
        var limit = if (rehearsedChanges > 0) minOf(firstPart, rehearsedChanges) else firstPart
        // A song already published can move while we are reading the next folder. Only then
        // start over with the committed catalog, so the ordinary move rules apply.
        repeat(WALKS) {
            try { return Scan(force).run(limit) }
            catch (changed: LibraryChanged) { limit = changed.limit }
        }
        throw java.io.IOException("Songs come and go while the music folder is read")
    }

    private class LibraryChanged(val limit: Int) : Exception()

    private class Existing(val id: String, val mtime: Long, val size: Long, val sidecar: String?, val created: Long)

    private inner class Scan(val force: Boolean) {
        val started = clock()
        val root = musicFolder.toRealPath()
        val folderArt = HashMap<String, String>()
        val mixesRoot = atmosFolder?.let { runCatching { it.toRealPath() }.getOrDefault(it) }
        val missing = MissingSongs(root, mixesRoot, deviceOf)
        fun entries() = walk(root, root, folderArt, mixesRoot, missing)

        val existing = db.read {
            query("SELECT id, path, mtime, size, lyrics_sidecar, created FROM track") { row ->
                row.string("path") to Existing(row.string("id"), row.long("mtime"), row.long("size"), row.stringOrNull("lyrics_sidecar"), row.long("created"))
            }.toMap()
        }
        // With no history there are no moves to match. Start showing albums while the walk
        // is still going, retaining only the next part and one file of lookahead.
        val fresh = existing.isEmpty() && db.read {
            long("SELECT EXISTS(SELECT 1 FROM track_identity) OR EXISTS(SELECT 1 FROM track_unreadable_v1) OR EXISTS(SELECT 1 FROM track_vanished_v1)") == 0L
        }
        val firstTags = ArtistTags()
        val previousMounts = db.read { sourceStamps(MOUNTS).keys }
        var mounts = emptySet<String>()
        val present = HashMap<String, FileEntry>()
        var unchanged = 0
        var waiting = 0
        var creditsDeferred = false
        /** Files still being copied beside the song they are of, by their own path. */
        var overlaps = emptyMap<String, Overlap>()
        val different = HashSet<String>()
        val identities = HashMap<String, String>()
        val withoutChangeTime = HashSet<String>()
        fun identity(relative: String): String = identities.getOrPut(relative) {
            com.legitimateapps.dulcet.server.musicFile(root, root.resolve(relative))?.let { file ->
                // Embedded artwork source maps use the same metadata-only audio stamp: routing
                // them through the image digest fallback would still read every embedded track.
                if (relative in present || fresh && relative.substringAfterLast('.').lowercase() in TrackInfo.AUDIO_SUFFIXES) trackFileIdentity(file).also {
                    if (!it.hasChangeTime) withoutChangeTime.add(relative)
                }.stamp else artworkFileIdentity(file)
            } ?: "missing"
        }
        // A broken file fails the same way every time, and until it is replaced there is nothing new to read in it.
        val unreadable = db.read { query("SELECT path,identity,failures,due FROM track_unreadable_v1") { it.string("path") to Unreadable(it.string("identity"),it.int("failures"),it.long("due")) }.toMap() }
        val adopted = ArrayList<List<String>>()
        val saveStamp = "INSERT INTO track_file_identity_v2(path,identity,legacy_cache) VALUES(?,?,0) ON CONFLICT(path) DO UPDATE SET identity=excluded.identity"
        // An older scanner can still run. Its next commit invalidates our grouping stamp.
        val regroupOld = existing.isNotEmpty() && db.read { groupsOutdated() }
        val importing = existing.isEmpty() || db.read { firstImportGoesOn() }

        fun run(first: Int): ScanResult {
            val files = ArrayList<FileEntry>()
            val incoming = if (fresh) entries().iterator() else null
            if (!fresh) entries().toCollection(files)
            // What a walk did not find is looked for once more, and walked for again if it is there.
            fun missed() = existing.keys - files.mapTo(HashSet()) { it.relative }
            var walks = 1
            while (files.isNotEmpty() && !missing.areGone(missed())) {
                if (walks++ == WALKS) throw java.io.IOException("Songs come and go while the music folder is read")
                files.clear(); folderArt.clear()
                entries().toCollection(files)
            }
            val mounted = missing.mounts()
            val away = if (force) emptySet() else previousMounts - mounted
            fun onMissingDrive(path: String) = away.any { path.startsWith("$it/") }
            files.removeAll { onMissingDrive(it.relative) }
            mounts = mounted + away
            if (files.isEmpty() && existing.isNotEmpty()) {
                log.warn("scan refused: no music files found; catalog retained")
                return ScanResult(0, 0, 0, 0, 1, "No music files found; catalog retained")
            }
            files.associateByTo(present) { it.relative }
            val absent = existing.keys.filter { it !in present && !onMissingDrive(it) }
            // Migration seeds old ids without fingerprints; fill them before an unchanged file moves.
            val missingFingerprints = db.read { query("SELECT path FROM track_identity WHERE fingerprint IS NULL OR fingerprint NOT LIKE 'packet-sha256:%'") { it.string("path") }.toSet() }
            // Versioned and separate from track rows: older scanners cannot overwrite the baseline.
            // Adopt an existing unchanged file without probing on upgrade. Edits hidden by the old
            // size/mtime predicate before adoption remain undetectable until its next identity change.
            val previousIdentities = db.read {
                query("SELECT path,identity FROM track_file_identity_v2") { it.string("path") to it.string("identity") }.toMap()
            }
            // Changed paths can trade recordings. Keep them with possible moves.
            val goneSizes = absent.mapTo(HashSet()) { existing.getValue(it).size }
            val together = ArrayList<FileEntry>()
            val arrivals = ArrayList<FileEntry>()
            overlaps = db.read {
                query("SELECT * FROM track_overlap_v1") { it.string("path") to Overlap(it.string("original"), it.string("stamp"), it.int("scans")) }.toMap()
            }
            val copies = ArrayList<FileEntry>()
            for (file in files) {
                val path = file.relative
                val old = existing[path]
                val retry = unreadable[path]
                if (old == null && retry == null) {
                    if (path in overlaps) { copies.add(file); continue }
                    (if (file.size in goneSizes) together else arrivals).add(file)
                    continue
                }
                val stamp = identity(path)
                val previous = previousIdentities[path]
                if (old != null && path !in missingFingerprints && old.mtime == file.mtime && old.size == file.size && old.sidecar == file.sidecar &&
                    (path in withoutChangeTime || previous == null || previous.startsWith("metadata-only:") || previous == stamp)) {
                    unchanged++
                    if (previous != stamp) adopted.add(listOf(path, stamp))
                    continue
                }
                if (old != null) different.add(path)
                if (retry != null && retry.identity == file.stamp(stamp) && started < retry.due) waiting++
                else (if (old != null || file.size in goneSizes) together else arrivals).add(file)
            }
            // Only now is it known which of the songs beside them changed.
            val copying = ArrayList<List<String>>()
            for (file in copies) {
                val copy = overlaps.getValue(file.relative)
                if (copy.scans < 3 && copy.original in present && copy.original !in different && copy.stamp == file.stamp(identity(file.relative))) {
                    waiting++
                    copying.add(listOf(file.relative))
                } else (if (file.size in goneSizes) together else arrivals).add(file)
            }
            if (overlaps.isNotEmpty()) db.write {
                batch("DELETE FROM track_overlap_v1 WHERE path=?", overlaps.keys.filter { it !in present || it in existing }.map { listOf(it) })
                batch("UPDATE track_overlap_v1 SET scans=scans+1 WHERE path=?", copying)
            }
            files.clear()
            var removals = absent
            var offset = 0
            var limit = first
            var total = ScanResult(0, 0, 0, unchanged, 0)
            do {
                val most = when {
                    importing -> limit
                    rehearsedChanges > 0 && together.size + arrivals.size - offset > rehearsedChanges -> (rehearsedChanges / 2).coerceAtLeast(1)
                    else -> Int.MAX_VALUE
                }
                if (incoming != null) {
                    while (arrivals.size <= most && incoming.hasNext()) arrivals.add(incoming.next())
                    mounts = missing.mounts() + away
                }
                val rest = arrivals.subList(offset, arrivals.size)
                val count = if (rest.size + together.size <= most) rest.size else endOfPart(rest, (most - together.size).coerceAtLeast(0))
                val partial = count < rest.size
                val changed = together + rest.take(count)
                if (fresh) {
                    present.clear()
                    changed.associateByTo(present) { it.relative }
                }

                val result = part(changed, removals, partial, total.failed, limit)
                total = result.copy(added = total.added + result.added, updated = total.updated + result.updated,
                    removed = total.removed + result.removed, failed = total.failed + result.failed)
                if (!partial || result.refused != null) break
                removals = emptyList()
                together.clear()
                if (fresh) arrivals.subList(0, count).clear() else offset += count
                limit = nextLimit(limit)
            } while (true)
            log.info("scan finished in {} ms: {}", clock() - started, total)
            return total
        }
    }

    private fun Scan.part(changed: List<FileEntry>, removed: List<String>, partial: Boolean, earlierFailures: Int, limit: Int): ScanResult {
        val artStamp = folderArt.toSortedMap().entries.joinToString("\n") { (dir,name) ->
            "$dir/$name:${if (name.isEmpty()) "none" else identity(if (dir.isEmpty()) name else "$dir/$name")}"
        }.let { java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray()).joinToString("") { byte -> "%02x".format(byte) } }
        // Pictures seen for the first time in this stamp format are adopted like the files above: their
        // songs, albums and artists have not changed, and saying so would send every client the whole library.
        val picturesKnown = db.read { string("SELECT value FROM meta WHERE key=?", FOLDER_ART_SOURCES) != null }
        val artChanged = picturesKnown && db.read { string("SELECT value FROM meta WHERE key=?",FOLDER_ART_STAMP) } != artStamp
        // Which folders' pictures changed. The stamp above covers the whole library, and going by it
        // alone a single new album told every client that every song had changed, on every scan.
        val folderPictures = folderArt.filterValues(String::isNotEmpty)
            .mapValues { (dir, name) -> "$name:${identity(if (dir.isEmpty()) name else "$dir/$name")}" }
        val changedPictures: (String) -> Boolean =
            if (!artChanged) { _ -> false }
            else db.read { sourceStamps(FOLDER_ART_SOURCES) }.let { previous -> { dir -> previous[dir] != folderPictures[dir] } }
        val artworkChanged = !partial && !force && changed.isEmpty() && picturesKnown && db.read {
            sourceStamps(EMBEDDED_ART_SOURCES) != embeddedArtSources(::identity) ||
                sourceStamps(ARTIST_ART_SOURCES) != artistArtSources(root, ::identity)
        }
        // All of that folder is read at once, so the last part of a first import does it.
        val mixes = if (partial) null else AtmosScan.read(db, atmosFolder, probe)
        // Adopting pictures goes the long way once: an album may have gained or lost its cover since the last scan.
        if (!regroupOld && !partial && !force && mounts == previousMounts && picturesKnown && !artworkChanged && !artChanged && changed.isEmpty() && removed.isEmpty()) {
            if (adopted.isNotEmpty()) db.write { batch(saveStamp, adopted) }
            if (mixes != null && mixes.hasChanges) rehearsed(changes = 0) { mixes.attach(this, clock()) }
            if (db.read { scanInProgress() }) db.write { finishScan() }
            afterLyricsScan()
            log.debug("scan unchanged in {} ms: tracks={} tags_read=0 unreadable={} identities_adopted={}", clock()-started, unchanged, waiting, adopted.size)
            return ScanResult(added = 0, updated = 0, removed = 0, unchanged = unchanged, failed = 0)
        }
        // The walk can be hours ahead of this part. Use today's size and time, and
        // never store a stamp for a different file from the one we actually probed.
        val stamps = java.util.concurrent.ConcurrentHashMap<String, String>()
        fun stillThere(relative: String): Boolean {
            val stamp = stamps[relative] ?: return false
            return com.legitimateapps.dulcet.server.musicFile(root, root.resolve(relative))
                ?.let { runCatching { trackFileIdentity(it).stamp }.getOrNull() } == stamp
        }
        // ffprobe is a process per file; a few in parallel keep a first scan short.
        val pool = java.util.concurrent.Executors.newFixedThreadPool(PROBE_THREADS)
        val failures = java.util.concurrent.atomic.AtomicInteger(0)
        val allFingerprints = java.util.concurrent.ConcurrentHashMap<String, String>()
        // Only what ffprobe said about a file counts against it, not a missing ffprobe or a file that went
        // away. ffprobe says the same of one that was gone for a moment, so it is asked twice, and the file has
        // to be there, and the one this scan began with, after each time.
        val broken = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val parsed = try {
            changed.map { file ->
                pool.submit<TrackInfo?> {
                    fun read(): TrackInfo {
                        val path = com.legitimateapps.dulcet.server.musicFile(root, root.resolve(file.relative)) ?: error("Missing file")
                        val before = trackFileIdentity(path)
                        stamps[file.relative] = before.stamp
                        val tags = probe.probe(path)
                        val source = com.legitimateapps.dulcet.server.musicFile(root, root.resolve(file.relative)) ?: error("Missing file")
                        allFingerprints[file.relative] = probe.fingerprint(source,tags.sampleRate,tags.channels)
                        return TrackInfo.from(file.relative, file.parent, file.name, before.modified.toMillis(), before.size, tags, file.sidecar)
                    }
                    try {
                        try { read() } catch (error: FfprobeException) { if (stillThere(file.relative)) read() else throw error }
                    } catch (error: Exception) {
                        failures.incrementAndGet()
                        if (error is FfprobeException && !error.isLate && stillThere(file.relative)) broken.add(file.relative)
                        log.warn("could not read tags of a file ({}): {}", file.name, error.plain())
                        null
                    } finally {
                        progress.incrementAndGet()
                    }
                }
            }.mapNotNull { it.get() }
        } finally {
            pool.shutdown()
        }
        val failed = failures.get()
        identities.putAll(stamps)
        val read = parsed.mapTo(HashSet()) { it.path }
        val deferred = if (importing || parsed.isEmpty()) emptyMap() else db.read {
            pendingCopies(parsed.filter { it.path !in existing }, existing.keys.filterTo(HashSet()) { it in present && it !in different }, allFingerprints)
        }.filterKeys { it !in overlaps }
        if (deferred.isNotEmpty() || read.any { it in overlaps }) db.write {
            batch("DELETE FROM track_overlap_v1 WHERE path=?", read.filter { it in overlaps }.map { listOf(it) })
            batch("INSERT INTO track_overlap_v1 VALUES(?,?,?,1)", deferred.map { (path, original) ->
                listOf(path, original, present.getValue(path).stamp(identity(path)))
            })
        }
        val probed = parsed.filter { it.path !in deferred }
        deferred.keys.forEach { allFingerprints.remove(it) }
        rememberUnreadable(changed.filter { it.relative in broken }.map { it.relative to it.stamp(identity(it.relative)) }, unreadable, if (fresh) unreadable.keys else present.keys, read)
        if (existing.isNotEmpty() && removed.size == existing.size && probed.isEmpty()) {
            log.warn("scan refused: no usable music files found; catalog retained")
            return ScanResult(0, 0, 0, unchanged, failed, "No usable music files found; catalog retained")
        }
        if (!partial && !fresh) progress.set(present.size)
        if (fresh) probed.forEach(firstTags::add)
        val legacyCredits = if (fresh) emptyList() else albumCredits(probed)
        fun writePart(probed: List<TrackInfo>, removed: List<String>, last: Boolean) = rehearsed(
            probed.size + removed.size, probed.takeIf { fresh && mixes == null },
            if (fresh && !partial) firstTags.candidates() else emptySet(),
            validate = {
                if (probed.any { !stillThere(it.path) } || removed.isNotEmpty() && !missing.areGone(removed)) throw LibraryChanged(limit)
            },
        ) {
            batch("INSERT OR IGNORE INTO track_album_credit SELECT id,? FROM track WHERE id=?", legacyCredits)
            val now = clock()
            val finishing = last && !partial
            val fingerprints = if (probed.size == allFingerprints.size) allFingerprints else probed.associate { it.path to allFingerprints.getValue(it.path) }
            // Persist only successful probes and unchanged adoptions. Failed reads must retry.
            live {
                batch(saveStamp, probed.map { listOf(it.path, stamps.getValue(it.path)) })
                if (finishing) batch(saveStamp, adopted)
                removed.forEach { execute("DELETE FROM track_file_identity_v2 WHERE path=?", it) }
            }
            execute("INSERT OR IGNORE INTO api_album_issued(id) SELECT id FROM album ORDER BY created,rowid")
            fun issued(id: String): Long = long("SELECT ordinal FROM api_album_issued WHERE id=?",id)
            // Seed legacy group ids unchanged before minting any new random identities.
            query("SELECT id FROM album a WHERE NOT EXISTS (SELECT 1 FROM api_group_identity WHERE type='album' AND id=a.id)") { it.string("id") }
                .forEach { execute("INSERT OR IGNORE INTO api_group_identity VALUES('album',?,?)", it, it) }
            query("SELECT id,name FROM artist a WHERE NOT EXISTS (SELECT 1 FROM api_group_identity WHERE type='artist' AND id=a.id)") { it.string("id") to it.string("name") }.forEach { (id,name) -> execute("INSERT OR IGNORE INTO api_group_identity VALUES('artist',?,?)", TrackInfo.artistId(name), id) }
            // An arrival can reuse a former name and make an obsolete key look current again.
            if (probed.isNotEmpty() || regroupOld) retireUnusedKeys()
            val relationships = Relationships(this)
            val oldGroups = query("SELECT id, album_id FROM track") { it.string("id") to it.string("album_id") }
            val oldReleases = query("SELECT id, mbz_album_id FROM track WHERE mbz_album_id <> ''") { it.string("id") to it.string("mbz_album_id") }
            data class OldCredit(val track:String,val role:String,val position:Int,val artist:String)
            val oldCredits=query("SELECT track_id,role,position,artist_id FROM track_artist") { OldCredit(it.string("track_id"),it.string("role"),it.int("position"),it.string("artist_id")) }
            val oldArtistMembers=oldCredits.groupBy { it.artist }
            fun artistSuccessors(members:List<OldCredit>):List<String> = members.mapNotNull { string("SELECT artist_id FROM track_artist WHERE track_id=? AND role=? AND position=?",it.track,it.role,it.position) }.distinct()

            val upgrade = finishing && regroupOld && groupsOutdated()
            if (upgrade) regroupAlbums(relationships)

            // Files that swapped names in one scan keep their identities only when the audio fingerprint is unique on both sides.
            val swapped = HashMap<String, String>()
            val swappedSources = HashSet<String>()
            val audioChanged = probed.filter { file ->
                file.path in existing && string("SELECT fingerprint FROM track_identity WHERE path = ?", file.path)
                    ?.let { it.startsWith("packet-sha256:") && it != fingerprints.getValue(file.path) } == true
            }.mapTo(HashSet()) { it.path }
            if (audioChanged.isNotEmpty()) {
                val newFpCounts = probed.groupingBy { fingerprints.getValue(it.path) }.eachCount()
                for (file in probed) {
                    val fp = fingerprints.getValue(file.path)
                    if (!fp.startsWith("packet-sha256:") || newFpCounts[fp] != 1) continue
                    if (file.path in existing && file.path !in audioChanged) continue
                    val owners = query("SELECT path, track_id FROM track_identity WHERE fingerprint = ?", fp) {
                        it.string("path") to it.string("track_id")
                    }
                    val ownerId = owners.map { it.second }.distinct().singleOrNull() ?: continue
                    val livePath = owners.filter { it.first in present }.map { it.first }.distinct().singleOrNull() ?: continue
                    if (livePath in audioChanged && existing[livePath]?.id == ownerId) {
                        swapped[file.path] = ownerId
                        swappedSources.add(livePath)
                    }
                }
            }
            val swappedIds = swapped.values.toSet()

            val arrivals = probed.filter { it.path !in existing }
            val gone = removed.mapNotNull { songAt(it) }
            // Songs that went in an earlier scan, read only when a file could bring one back.
            val remembered = if (probed.isEmpty()) emptyList() else
                query("SELECT $SONG_COLUMNS FROM track_vanished_v1 WHERE gone >= ? AND id NOT IN (SELECT id FROM track)", now - REMEMBER_VANISHED_MILLIS, map = ::knownSong)
            val existingIds = oldGroups.mapTo(HashSet()) { it.first }
            val replacements = replacements(gone, remembered, arrivals, fingerprints, existingIds -
                (removed + swappedSources).map { existing.getValue(it).id }.toSet(),
                staying = { folder -> songsIn(folder).filter { it.path in present }.mapNotNullTo(HashSet()) { it.key } },
                owners = { audio -> query("SELECT track_id FROM track_identity WHERE fingerprint = ?", audio) { it.string("track_id") } })
            val vanished = (remembered + gone).associateBy { it.id }
            val overwritten = ArrayList<KnownSong>()
            // Songs that kept their id on a file of another release: their old album's id is not for the new one.
            val otherRelease = HashSet<String>()
            val existingById = swappedSources.map { existing.getValue(it) }.associateBy { it.id }

            // Audio another known file held before this scan: songs swapped between paths, not a better copy.
            val heldElsewhere = probed.filter { file ->
                file.path in existing && long("SELECT COUNT(*) FROM track_identity WHERE fingerprint=? AND path<>?", fingerprints.getValue(file.path), file.path) > 0
            }.mapTo(HashSet()) { it.path }
            val swappedPriors = if (swappedSources.isEmpty()) emptyMap() else swappedSources.mapNotNull { path -> songAt(path)?.let { path to it } }.toMap()
            (removed + swappedSources).forEach { path ->
                val id = existing.getValue(path).id
                relationships.song(id)
                execute("DELETE FROM track WHERE path = ?", path)
                execute("DELETE FROM track_artist WHERE track_id = ?", id)
                execute("DELETE FROM track_genre WHERE track_id = ?", id)
            }
            val claimed = HashMap<String, String>()
            query("SELECT id, path FROM track") { it.string("id") to it.string("path") }.forEach { (id, path) -> claimed[id] = path }
            for (rawTrack in probed) {
                fun credit(c: Credit): Credit = c.copy(id = groupId("artist", c.id))
                // A former title key can itself be a legacy album's public id.
                val album = string("SELECT id FROM api_group_identity WHERE type='album' AND key=?", rawTrack.albumId) ?: "new:${rawTrack.albumId}"
                val track = rawTrack.copy(artists=rawTrack.artists.map(::credit), albumArtists=rawTrack.albumArtists.map(::credit), composers=rawTrack.composers.map(::credit), albumId=album)
                val previous = existing[track.path]
                val prior = if (track.path in swappedSources) swappedPriors[track.path] else previous?.let { songAt(track.path) }
                if (previous != null && track.path !in swappedSources) {
                    relationships.song(previous.id)
                    execute("DELETE FROM track WHERE path = ?", track.path)
                    execute("DELETE FROM track_artist WHERE track_id = ?", previous.id)
                    execute("DELETE FROM track_genre WHERE track_id = ?", previous.id)
                    claimed.remove(previous.id)
                }
                val fingerprint = fingerprints.getValue(track.path)
                val priorFingerprint=string("SELECT fingerprint FROM track_identity WHERE path=?",track.path)
                val sameAudio=priorFingerprint == null || !priorFingerprint.startsWith("packet-sha256:") || priorFingerprint == fingerprint
                val stored = if(sameAudio) string("SELECT track_id FROM track_identity WHERE path = ?", track.path) else null
                val moved = swapped[track.path] ?: query("SELECT path, track_id FROM track_identity WHERE fingerprint = ?", fingerprint) { it.string("path") to it.string("track_id") }
                    .filter { it.first !in present && it.second !in claimed && it.second !in swappedIds }.map { it.second }.distinct().singleOrNull()
                val legacyCandidate = rawTrack.candidateId()
                val legacy = query("SELECT path FROM track_identity WHERE track_id = ? AND fingerprint IS NULL", legacyCandidate) { it.string("path") }
                    .takeIf { paths -> paths.isNotEmpty() && paths.none { it in present } && legacyCandidate !in claimed && legacyCandidate !in swappedIds }?.let { legacyCandidate }
                // New audio overwriting a file the catalog still holds, when its tags say it is the same song
                // (SongKey), is a re-download or quality upgrade: it keeps its id, playlists, stars and
                // plays. If another file held that audio, the length has to agree too.
                // A move to a vanished path's id comes first; anything else is a new song with a new id.
                val rewrittenInPlace = previous?.id?.takeIf {
                    it !in swappedIds && !sameAudio && prior?.key != null && prior.key == track.songKey() && (track.path !in heldElsewhere && !prior.key.numbered || prior.lasts(track.duration))
                }
                // A replacement paired above takes the vanished song's id, after any exact match.
                val upgraded = replacements.songs[track.path]?.takeIf { previous == null && stored == null && moved == null && it.id !in claimed && it.id !in swappedIds }
                var id = previous?.id?.takeIf { sameAudio } ?: stored ?: moved ?: rewrittenInPlace ?: upgraded?.id ?: legacy ?: java.util.UUID.randomUUID().toString()
                val holder = claimed[id]
                if (holder != null && holder != track.path) id = java.util.UUID.randomUUID().toString()
                // Lyrics fetched for the old audio may be timed for another master; look them up again.
                val upgradedHere = upgraded != null && id == upgraded.id
                if (id == rewrittenInPlace || upgradedHere) { val replaced = id; live { execute("DELETE FROM lyrics_cache WHERE track_id = ?", replaced) } }
                // The old file's identity goes with its id, so a file returning at that path is a new song.
                if (upgradedHere) execute("DELETE FROM track_identity WHERE path = ? AND track_id = ?", upgraded!!.path, id)
                claimed[id] = track.path
                val created = previous?.created?.takeIf { previous.id == id } ?: swapped[track.path]?.let { existingById[it]?.created } ?: vanished[id]?.created ?: now
                if (prior != null && prior.id != id) overwritten.add(prior)
                // New tags on a file, and a better copy in its folder, keep the album, whatever release they name. A
                // file from another folder or a later scan has to be of the same release: it may be another edition.
                val origin = if (prior?.id == id) null else vanished[id]
                if (origin != null && origin.release != track.mbzAlbumId.orEmpty() &&
                    (origin.id !in existingIds || upgradedHere && origin.path.folder() != track.path.folder())) otherRelease.add(id)
                relationships.album(track.albumId)
                (track.artists + track.albumArtists).forEach { relationships.artist(it.id) }
                insertTrack(id, track, created = created, updated = now)
                track.profile?.let { execute("INSERT INTO track_profile VALUES(?,?)", id, it) }
                execute("INSERT INTO track_identity VALUES (?,?,?) ON CONFLICT(path) DO UPDATE SET track_id = excluded.track_id, fingerprint = excluded.fingerprint", track.path, id, fingerprint)
            }
            val confirmed = if (finishing) {
                val tags = if (fresh) firstTags else ArtistTags().also { it.read(this) }
                tags.resolve(this, relationships, upgrade)
            } else emptyMap()
            inferCompilations(relationships)
            val availabilityChanged = ((existingIds - claimed.keys) + (claimed.keys - existingIds)).toList()
            rememberVanished((gone + overwritten).filter { it.id !in claimed && it.id !in replacements.settled }, replacements.settled, availabilityChanged, now)
            // A full retag keeps the album identity. Many-to-one changes merge onto a
            // deterministic survivor; a split gets separate random successors.
            // A song that came back stands for the album it left, unless that album was merged or split since.
            val returned = remembered.filter { it.id in claimed && long("SELECT COUNT(*) FROM api_identity WHERE type='album' AND id=? AND reason IN ('merged','split')", it.albumId) == 0L }
            val oldMembers = oldGroups + returned.map { it.id to it.albumId }
            val oldAlbums = oldMembers.filter { it.first !in otherRelease }.groupBy { it.second }
            // Reconciliation compares each former group's members with the current catalog.
            // Read that catalog once: querying SQLite inside the group comparisons makes a
            // small incremental scan perform millions of statements on a large library.
            val currentTracks = query("SELECT id,album_id,mbz_album_id FROM track") {
                Triple(it.string("id"), it.string("album_id"), it.stringOrNull("mbz_album_id"))
            }
            val formerAlbums = FormerAlbums(oldAlbums.mapValues { (_, members) -> members.map { it.first } }, currentTracks.associate { it.first to it.second })
            val releaseByTrack = currentTracks.associate { it.first to it.third }
            val unresolved = query("SELECT DISTINCT album_id FROM track") { it.string("album_id") }
                .filter { id -> long("SELECT COUNT(*) FROM api_group_identity WHERE type='album' AND id=?",id) == 0L }
            for (candidate in unresolved) {
                val complete = formerAlbums.wholeIn(candidate).sortedWith(compareBy(::issued).thenBy { it })
                val id = complete.firstOrNull() ?: java.util.UUID.randomUUID().toString()
                execute("INSERT OR IGNORE INTO api_album_issued(id) VALUES(?)",id)
                execute("INSERT INTO api_group_identity(type,key,id) VALUES('album',?,?) ON CONFLICT(type,key) DO UPDATE SET id=excluded.id",candidate.removePrefix("new:"),id)
                relationships.merge(candidate,id)
                execute("UPDATE track SET album_id=? WHERE album_id=?",id,candidate)
                formerAlbums.move(candidate, id)
            }
            // A release can acquire an existing key before a complete retag is considered above.
            // Include the former complete groups too, so that the oldest issued id still wins.
            val releaseGroups = query("SELECT DISTINCT album_id,mbz_album_id FROM track WHERE mbz_album_id IS NOT NULL AND mbz_album_id<>''") {
                it.string("mbz_album_id") to it.string("album_id")
            }.groupBy({ it.first }, { it.second })
            val completeAlbumsByRelease = oldAlbums.mapNotNull { (id, members) ->
                val release = releaseByTrack[members.first().first]?.takeIf { it.isNotEmpty() }
                if (release != null && members.all { releaseByTrack[it.first] == release }) release to id else null
            }.groupBy({ it.first }, { it.second })
            val releaseMerges = LinkedHashMap<String,String>()
            // Of the albums a release brought together, those that were it before the scan.
            val releaseBefore = oldReleases.toMap()
            val mergedInto = HashMap<String,Set<String>>()
            for ((release, current) in releaseGroups) {
                val complete = completeAlbumsByRelease[release].orEmpty()
                val candidates = (current + complete).distinct()
                candidates.forEach { execute("INSERT OR IGNORE INTO api_album_issued(id) VALUES(?)",it) }
                val survivor = candidates.minWithOrNull(compareBy(::issued).thenBy { it }) ?: continue
                if (candidates.size > 1) {
                    val same = candidates.filterTo(HashSet()) { id -> oldAlbums[id]?.any { releaseBefore[it.first] == release } == true }.ifEmpty { setOf(survivor) }
                    candidates.forEach { mergedInto[it] = same }
                }
                for (loser in candidates.filter { it != survivor }) {
                    relationships.merge(loser,survivor)
                    execute("UPDATE track SET album_id=? WHERE album_id=?",survivor,loser)
                    execute("UPDATE api_group_identity SET id=? WHERE type='album' AND id=?",survivor,loser)
                    releaseMerges[loser] = survivor
                }
            }
            // Preserve a completely renamed artist group, including all credit roles.
            for ((oldId,members) in oldArtistMembers) {
                if (long("SELECT COUNT(*) FROM track_artist WHERE artist_id=?",oldId)>0) continue
                val next=artistSuccessors(members)
                if(next.size == 1 && next.single() !in oldArtistMembers) {
                    val replacement=next.single()
                    relationships.artist(oldId);relationships.artist(replacement)
                    execute("UPDATE track SET artist_id=? WHERE artist_id=?",oldId,replacement)
                    execute("UPDATE track SET album_artist_id=? WHERE album_artist_id=?",oldId,replacement)
                    execute("UPDATE track_artist SET artist_id=? WHERE artist_id=?",oldId,replacement)
                    execute("UPDATE api_group_identity SET id=? WHERE type='artist' AND id=?",oldId,replacement)
                }
            }
            regroup(folderArt, relationships, confirmed, changedPictures, picturesKnown, root, ::identity, now)
            val finalTracks=query("SELECT id,path,album_id FROM track") { Triple(it.string("id"),it.string("path"),it.string("album_id")) }
            val albumNow=finalTracks.associate { it.first to it.third }
            val albumsNow=albumNow.values.toSet()
            // Before the albums' rows go over to their successors below.
            val existedBefore = oldGroups.mapTo(HashSet()) { it.second }
            val away by lazy { query("SELECT id,album_id FROM track_vanished_v1") { it.string("album_id") to it.string("id") }.groupBy({ it.first },{ it.second }) }
            val libraryMoves = oldMembers.groupBy({ it.second },{ it.first }).mapNotNull { (oldId,members) ->
                val songs = members.distinct()
                val present = songs.filter { it in albumNow }
                if (present.isEmpty()) return@mapNotNull null
                // Where the album itself goes on. Songs of another edition don't take it with them.
                val places = oldAlbums[oldId].orEmpty().mapNotNull { albumNow[it.first] }
                val stays = oldId in albumsNow
                val next = releaseMerges[oldId] ?: oldId.takeIf { stays } ?: places.distinct().singleOrNull()
                val divided = next == null && places.isNotEmpty()
                // It joined an album that was there already, and may hold many songs nobody added with this one.
                val joined = mergedInto[oldId] ?: next?.takeIf { it != oldId && it in existedBefore }?.let(::setOf)
                val ends = divided || joined != null && oldId !in joined
                val elsewhere = present.filter { albumNow[it] != next }
                if (!ends && next == oldId && elsewhere.isEmpty()) return@mapNotNull null
                LibraryMove(oldId, elsewhere, if (ends) (songs + away[oldId].orEmpty()).distinct() else null, joined.orEmpty(),
                    if (divided) places.groupingBy { it }.eachCount().entries.sortedWith(compareBy({ -it.value },{ it.key })).first().key else null)
            }
            if (libraryMoves.isNotEmpty()) live { libraryMoves.forEach { moveLibraryAlbum(it,now) } }
            for ((oldId,survivor) in releaseMerges) {
                remapUserItem("album",oldId,survivor)
                recordReplacement("album",oldId,listOf(survivor),"merged",now)
            }
            for ((oldId,members) in oldAlbums) {
                if (oldId in releaseMerges) continue
                if (oldId in albumsNow) continue
                val next=members.mapNotNull { albumNow[it.first] }.distinct()
                if(next.size == 1) { remapUserItem("album",oldId,next.single()); recordReplacement("album",oldId,next,"merged",now) }
                else if(next.size > 1) recordReplacement("album",oldId,next,"split",now)
            }
            for ((oldId,members) in oldArtistMembers) {
                if (long("SELECT COUNT(*) FROM artist WHERE id=?",oldId)>0) continue
                val next=artistSuccessors(members)
                // Composer-only credits have no artist catalog row. Keeping the same credit
                // is not a merge, and must not remap user state or repeat a self-tombstone.
                if (next == listOf(oldId)) continue
                if(next.size == 1) { remapUserItem("artist",oldId,next.single()); recordReplacement("artist",oldId,next,"merged",now) }
                else if(next.size > 1) recordReplacement("artist",oldId,next,"split",now)
            }
            if (finishing && earlierFailures == 0 && failed == 0 && waiting == 0) retireUnusedKeys()
            val scanId=java.util.UUID.randomUUID().toString()
            val paths=probed.map { it.path }.toSet()
            // A removal, split or merge changes the album measurement even for unchanged files.
            val membership = finalTracks.groupBy({ it.third }, { it.first }).mapValues { it.value.toSet() }
            val albumsBefore = oldGroups.groupBy { it.second }
            val dirty = albumsBefore.filter { (id, members) ->
                id in membership && members.map { it.first }.toSet() != membership[id]
            }.keys + finalTracks.filter { it.second in paths && it.third in albumsBefore }.map { it.third }
            live { batch("UPDATE track SET measured_album_gain=NULL, measured_album_peak=NULL WHERE album_id=? AND measured_album_gain IS NOT NULL",
                dirty.map { listOf(it) }) }
            val changedTracks=finalTracks.filter { it.second in paths }
            val trackIds=changedTracks.map { it.first }.toSet()
            val albumIds=changedTracks.map { it.third }.toSet()
            val artistIds=query("SELECT track_id,artist_id FROM track_artist WHERE role IN ('artist','albumartist')") { it.string("track_id") to it.string("artist_id") }.filter { it.first in trackIds }.map { it.second }.toSet()
            live {
            fun pending(column:String,new:Set<String>):String {
                val old=string("SELECT $column FROM wishlist_scan_pending WHERE id='pending'")
                val values=old?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) as kotlinx.serialization.json.JsonArray }?.map { (it as JsonPrimitive).content }.orEmpty()
                return kotlinx.serialization.json.JsonArray((values+new).distinct().map { JsonPrimitive(it) }).toString()
            }
            val tracksJson=pending("track_ids",trackIds);val albumsJson=pending("album_ids",albumIds);val artistsJson=pending("artist_ids",artistIds)
            execute("INSERT INTO wishlist_scan_pending VALUES('pending',?,?,?,?,0) ON CONFLICT(id) DO UPDATE SET scan_id=excluded.scan_id,track_ids=excluded.track_ids,album_ids=excluded.album_ids,artist_ids=excluded.artist_ids,next_attempt=0",scanId,tracksJson,albumsJson,artistsJson)
            }
            if (finishing) finishScan()
            else execute("INSERT INTO meta(key,value) VALUES(?,'going on') ON CONFLICT(key) DO NOTHING", if (importing) FIRST_IMPORT else PARTIAL_SCAN)
            if (finishing && !creditsDeferred) execute("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", GROUPS, scanId)
            execute("INSERT INTO meta(key,value) VALUES('discover_scan_stamp',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",scanId)
            execute("INSERT INTO meta(key, value) VALUES('last_scan', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", Instant.ofEpochMilli(now).toString())
            if (finishing) mixes?.attach(this, now)
            execute("INSERT INTO meta(key, value) VALUES('folder_count', ?) ON CONFLICT(key) DO UPDATE SET value = excluded.value", folderArt.size.toString())
            execute("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",FOLDER_ART_STAMP,artStamp)
            if (mounts != previousMounts) saveSourceStamps(MOUNTS, mounts.associateWith { "" })
            if (artChanged || !picturesKnown) saveSourceStamps(FOLDER_ART_SOURCES, folderPictures)
            ScanDelta(scanId,trackIds,albumIds,artistIds)
        }.also { delta ->
            afterLyricsScan()
            runCatching { afterCatalogCommit(delta) }.onFailure { log.warn("wish fulfilment wakeup deferred") }
        }

        if (rehearsedChanges <= 0 || probed.size + removed.size <= rehearsedChanges || removed.isEmpty()) {
            writePart(probed, removed, true)
        } else {
            val independent = db.read { independentArrivals(probed.filter { it.path !in existing }, removed.toSet(), allFingerprints) }
            val pending = probed.associateByTo(LinkedHashMap()) { it.path }
            val gone = removed.toMutableSet()
            var entries = independent.keys.map { present.getValue(it) }
            // A move takes two changes, and its old row stays in the catalog until its new one goes in.
            while (entries.isNotEmpty() && pending.size + gone.size > rehearsedChanges) {
                val end = endOfPart(entries, (rehearsedChanges / 2).coerceAtLeast(1))
                val batch = entries.take(end).map { pending.remove(it.relative)!! }
                val sources = batch.mapNotNull { independent.getValue(it.path) }
                gone.removeAll(sources.toSet())
                writePart(batch, sources, pending.isEmpty() && gone.isEmpty())
                entries = entries.subList(end, entries.size)
            }
            if (pending.isNotEmpty()) writePart(pending.values.toList(), gone.toList(), true)
            else gone.chunked(rehearsedChanges).let { parts ->
                parts.forEachIndexed { index, paths -> writePart(emptyList(), paths, index == parts.lastIndex) }
            }
        }
        if (partial && probed.any { !Files.exists(root.resolve(it.path)) }) throw LibraryChanged(nextLimit(limit))
        if (fresh) { identities.clear(); withoutChangeTime.clear() }
        return ScanResult(probed.count { it.path !in existing }, probed.count { it.path in existing }, removed.size, unchanged, failed)
    }

    private fun nextLimit(limit: Int) = maxOf(limit, minOf(limit * 2, rehearsedChanges))

    /** A new song has no source, a move goes with its one source. Swaps, retags and ambiguous
     * copies still need to be considered together, even when the files are all the same size. */
    private fun Db.Session.independentArrivals(arrivals: List<TrackInfo>, removed: Set<String>, fingerprints: Map<String, String>): Map<String, String?> {
        val counts = fingerprints.values.groupingBy { it }.eachCount()
        val sources = LinkedHashMap<String, String?>()
        // Before probing, every arrival the size of a missing file was a possible move.
        val keys by lazy {
            val known = removed.mapNotNullTo(HashSet<SongKey>()) { songAt(it)?.key }
            query("SELECT $SONG_COLUMNS FROM track_vanished_v1", map = ::knownSong).mapNotNullTo(known) { it.key }
        }
        val legacy by lazy { query("SELECT track_id FROM track_identity WHERE fingerprint IS NULL") { it.string("track_id") }.toSet() }
        for (file in arrivals) {
            val audio = fingerprints.getValue(file.path)
            if (long("SELECT EXISTS(SELECT 1 FROM track_identity WHERE fingerprint=? OR path=?)", audio, file.path) == 0L &&
                file.candidateId() !in legacy && file.songKey()?.let { it in keys } != true) {
                sources[file.path] = null
                continue
            }
            if (counts[audio] != 1) continue
            val source = string("""SELECT t.path FROM track_identity i JOIN track t ON t.path=i.path AND t.id=i.track_id
                WHERE i.fingerprint=? AND t.artist=? AND t.album_artist=? AND t.album=? AND COALESCE(t.mbz_album_id,'')=?
                AND NOT EXISTS (SELECT 1 FROM track_identity WHERE fingerprint=i.fingerprint AND track_id<>i.track_id)
                AND NOT EXISTS (SELECT 1 FROM track_identity WHERE path=? AND track_id<>i.track_id)""",
                audio, file.artistDisplay, file.albumArtistDisplay, file.album, file.mbzAlbumId.orEmpty(), file.path) ?: continue
            if (source !in removed) continue
            val composers = query("""SELECT name FROM track_artist WHERE track_id=(SELECT id FROM track WHERE path=?)
                AND role='composer' ORDER BY position""", source) { it.string("name") }
            if (composers == file.composers.map { it.name }) sources[file.path] = source
        }
        return sources
    }

    /** How many of [files] a part of at most [part] takes: up to where the folder above changes, or at least the folder, so that no album is shown by halves. */
    private fun endOfPart(files: List<FileEntry>, part: Int): Int {
        fun last(folder: (FileEntry) -> String) = (minOf(part, files.size - 1) downTo part / 2 + 1).firstOrNull { folder(files[it]) != folder(files[it - 1]) }
        return last { it.parent.folder() } ?: last { it.parent } ?: minOf(part, files.size)
    }

    /**
     * Runs the closing work of a scan so that its write lasts only as long as the changes themselves.
     * A first import or another one that touches most songs is written directly: worked out before,
     * all of it would have to be held in memory. Reading goes on either way.
     */
    private fun <T> rehearsed(changes: Int, additions: List<TrackInfo>? = null, artists: Set<String> = emptySet(), validate: () -> Unit = {}, work: Db.Session.() -> T): T {
        if (changes <= rehearsedChanges) {
            val started = System.nanoTime()
            val rehearsal = Rehearsal.of(db, additions, artists, work)
            val ready = System.nanoTime()
            validate()
            if (db.write { rehearsal.perform(this) }) {
                log.debug("scan changes worked out in {} ms and written in {} ms: {} steps", (ready - started) / 1_000_000, (System.nanoTime() - ready) / 1_000_000, rehearsal.size)
                return rehearsal.result
            }
            log.debug("catalog changed during scan, retrying")
        }
        validate()
        return db.write(work)
    }

    private class Overlap(val original: String, val stamp: String, val scans: Int)

    /** Give a replacement three scans to finish before issuing a second id. Once the old file
     * goes, the new one is an ordinary arrival, subject to the same move and replacement rules. */
    private fun Db.Session.pendingCopies(arrivals: List<TrackInfo>, unchanged: Set<String>, fingerprints: Map<String, String>): Map<String, String> {
        val pending = mutableMapOf<String, String>()
        for ((folder, files) in arrivals.groupBy { it.parentDir }) {
            val songs = songsIn(folder).groupBy { it.key }
            for ((key, copies) in files.groupBy { it.songKey() }) {
                val file = copies.singleOrNull() ?: continue
                val song = songs[key ?: continue]?.singleOrNull() ?: continue
                if (song.path !in unchanged || !song.lasts(file.duration)) continue
                if (long("SELECT EXISTS(SELECT 1 FROM track_identity WHERE path=? OR fingerprint=?)", file.path, fingerprints.getValue(file.path)) == 0L)
                    pending[file.path] = song.path
            }
        }
        return pending
    }

    private data class Unreadable(val identity: String, val failures: Int, val due: Long)

    /** While this stays the same, reading the file again finds what was found before. */
    private fun FileEntry.stamp(identity: String) = "$mtime|$size|$identity"

    /**
     * A network folder can fail for a moment as well, so a file that could not be read gets a second
     * chance after an hour and a third after a day; from then on once a week, unless it changes.
     */
    private fun rememberUnreadable(failed: List<Pair<String, String>>, before: Map<String, Unreadable>, present: Set<String>, read: Set<String>) {
        val settled = before.keys.filter { it !in present || it in read }
        if (failed.isEmpty() && settled.isEmpty()) return
        val now = clock()
        db.write {
            batch("DELETE FROM track_unreadable_v1 WHERE path=?", settled.map { listOf(it) })
            batch("INSERT OR REPLACE INTO track_unreadable_v1(path,identity,failures,due) VALUES(?,?,?,?)", failed.map { (path, identity) ->
                val failures = (before[path]?.takeIf { it.identity == identity }?.failures ?: 0) + 1
                listOf(path, identity, failures, now + (UNREADABLE_WAITS.getOrNull(failures - 1) ?: UNREADABLE_WAITS.last()))
            })
        }
    }

    private fun Db.Session.remapUserItem(type: String, old: String, replacement: String) {
        execute("UPDATE api_group_identity SET id=? WHERE type=? AND id=?",replacement,type,old)
        live { remapUserState(type, old, replacement) }
    }

    /**
     * What a scan did to album [old]. Its songs [elsewhere] are not in the album that goes on for it. [all] are its
     * songs, also those whose files are away, when none does for a person who had none of [unless] in their library:
     * it was divided, or joined one of those. [largest] is the part of a divided one with most of its songs.
     */
    private class LibraryMove(val old: String, val elsewhere: List<String>, val all: List<String>?, val unless: Set<String>, val largest: String?)

    /**
     * Whoever added an album added its songs, so none of them leaves their library with the album, and no other
     * songs come in through the album it became part of. A favourite and a rating have no such meaning for songs,
     * so those of a divided album go to its largest part.
     */
    private fun Db.Session.moveLibraryAlbum(move: LibraryMove, now: Long) {
        val clocks = long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_state_mutation'") > 0
        for ((user, added) in query("SELECT user_id,added FROM library_item WHERE item_type='album' AND item_id=?", move.old) { it.string("user_id") to it.long("added") }) {
            val ends = move.all != null && move.unless.none { long("SELECT COUNT(*) FROM library_item WHERE user_id=? AND item_type='album' AND item_id=?", user, it) > 0 }
            for (song in if (ends) move.all!! else move.elsewhere) {
                // Not something the person did now: what they did to the song or the album before keeps its time.
                val quiet = clocks && execute("INSERT OR IGNORE INTO api_state_mutation(user_id,item_id) VALUES(?,?)", user, song) > 0
                if (execute("INSERT OR IGNORE INTO library_item(user_id,item_type,item_id,added) VALUES(?,'song',?,?)", user, song, added) > 0 && clocks)
                    execute("""INSERT INTO api_state_clock(user_id,item_id,field,at) SELECT user_id,?,field,at FROM api_state_clock WHERE user_id=? AND item_id=? AND field='library'
                        ON CONFLICT(user_id,item_id,field) DO UPDATE SET at=MAX(api_state_clock.at,excluded.at)""", song, user, move.old)
                if (quiet) execute("DELETE FROM api_state_mutation WHERE user_id=? AND item_id=?", user, song)
                libraryReceived(user, song, now)
            }
            if (ends) {
                execute("DELETE FROM library_item WHERE user_id=? AND item_type='album' AND item_id=?", user, move.old)
                if (clocks) execute("DELETE FROM api_state_clock WHERE user_id=? AND item_id=? AND field='library'", user, move.old)
            }
        }
        if (move.largest != null) remapUserState("album", move.old, move.largest)
    }

    /** Tells the person's apps that their library is another one, and that [item] is in it since now, however old its row is. */
    private fun Db.Session.libraryReceived(user: String, item: String, now: Long) {
        markLibraryChanged(user, now)
        if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_library_receipt'") > 0)
            execute("INSERT INTO api_library_receipt(user_id,item_id,at) SELECT ?,?,CAST(value AS INTEGER) FROM meta WHERE key=? ON CONFLICT(user_id,item_id) DO UPDATE SET at=excluded.at", user, item, "library_changed:$user")
    }

    private fun Db.Session.remapUserState(type: String, old: String, replacement: String) {
        val clocksSuppressed = if(long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_state_mutation'")>0) {
            query("SELECT user_id FROM annotation WHERE item_id IN (?,?) UNION SELECT user_id FROM library_item WHERE item_id IN (?,?)",old,replacement,old,replacement) { it.string("user_id") }.flatMap { user ->
                listOf(old,replacement).mapNotNull { item ->
                    if(execute("INSERT OR IGNORE INTO api_state_mutation(user_id,item_id) VALUES(?,?)",user,item)>0) user to item else null
                }
            }
        } else emptyList()
        val ratings = if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_rating'") > 0) {
            query("""SELECT r.user_id,r.item_id,r.value,r.legacy_value,COALESCE(a.rating,0) AS survivor_rating
                FROM api_rating r LEFT JOIN annotation a ON a.user_id=r.user_id AND a.item_id=? AND a.item_type=?
                WHERE r.item_id IN (?,?) ORDER BY (r.item_id=?) DESC""",replacement,type,old,replacement,replacement) { r ->
                if (r.string("item_id") == replacement || r.int("survivor_rating") == 0) listOf<Any?>(r.string("user_id"),replacement,r.int("value"),r.int("legacy_value")) else null
            }.filterNotNull().distinctBy { it[0] }
        } else emptyList()
        if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_state_clock'") > 0) {
            execute("""INSERT INTO api_state_clock(user_id,item_id,field,at)
                SELECT user_id,?,field,at FROM api_state_clock WHERE item_id=?
                ON CONFLICT(user_id,item_id,field) DO UPDATE SET at=MAX(api_state_clock.at,excluded.at)""",replacement,old)
            execute("DELETE FROM api_state_clock WHERE item_id=?",old)
        }
        execute("""INSERT INTO annotation SELECT user_id, item_type, ?, starred, rating, play_count, NULLIF(played,0) FROM annotation
            WHERE item_type = ? AND item_id = ?
            ON CONFLICT(user_id,item_type,item_id) DO UPDATE SET
            starred = CASE WHEN annotation.starred IS NULL THEN excluded.starred WHEN excluded.starred IS NULL THEN annotation.starred ELSE MIN(annotation.starred,excluded.starred) END,
            rating = CASE WHEN annotation.rating > 0 THEN annotation.rating ELSE excluded.rating END,
            play_count = annotation.play_count + excluded.play_count,
            played = CASE WHEN NULLIF(annotation.played,0) IS NULL THEN NULLIF(excluded.played,0) WHEN NULLIF(excluded.played,0) IS NULL THEN NULLIF(annotation.played,0) ELSE MAX(annotation.played,excluded.played) END""", replacement, type, old)
        query("SELECT user_id FROM library_item WHERE item_type = ? AND item_id = ?", type, old) { it.string("user_id") }.forEach { libraryReceived(it, replacement, clock()) }
        execute("INSERT INTO library_item(user_id, item_type, item_id, added) SELECT user_id, item_type, ?, added FROM library_item WHERE item_type = ? AND item_id = ? ON CONFLICT(user_id,item_type,item_id) DO UPDATE SET added=MIN(library_item.added,excluded.added)", replacement, type, old)
        if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_play_parent'") > 0)
            execute("UPDATE api_play_parent SET item_id=? WHERE item_type=? AND item_id=?", replacement, type, old)
        execute("DELETE FROM annotation WHERE item_type = ? AND item_id = ?", type, old)
        execute("DELETE FROM library_item WHERE item_type = ? AND item_id = ?", type, old)
        if (long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_rating'") > 0) {
            execute("DELETE FROM api_rating WHERE item_id=?",old)
            ratings.forEach { row -> execute("INSERT INTO api_rating(user_id,item_id,value,legacy_value) VALUES(?,?,?,?) ON CONFLICT(user_id,item_id) DO UPDATE SET value=excluded.value,legacy_value=excluded.legacy_value",*row.toTypedArray()) }
        }
        clocksSuppressed.forEach { (user,item) -> execute("DELETE FROM api_state_mutation WHERE user_id=? AND item_id=?",user,item) }
    }

    private fun String.folder(): String = substringBeforeLast('/', "")

    /** What the tags say a song is. Two files with equal keys in one folder are copies of one song. */
    private data class SongKey(val title: String, val artist: String, val album: String, val disc: Int, val track: Int) {
        /** The title says less than a name does: only the same folder and length make it the same song. */
        val numbered = PlaceholderTags.isNumbered(title)
    }

    /** Null when the tags don't place the song: an untagged file's title is its file name, and a ripper fills in names it doesn't know. */
    private fun songKey(title: String, artist: String, album: String, disc: Int?, track: Int?): SongKey? {
        if (track == null || PlaceholderTags.isAlbum(album) || PlaceholderTags.isArtist(artist) || PlaceholderTags.isTitle(title)) return null
        fun normal(text: String) = Normalizer.normalize(text.trim().lowercase().replace(SPACES, " "), Normalizer.Form.NFC)
        return SongKey(normal(title), normal(artist), normal(album), disc ?: 1, track)
    }

    private fun TrackInfo.songKey(): SongKey? = songKey(title, artistDisplay, album, discNo, trackNo)

    /** A song as the catalog has it, or had it before its file went. */
    private data class KnownSong(
        val id: String, val path: String, val title: String, val artist: String, val album: String, val albumId: String, val release: String,
        val trackNo: Int?, val discNo: Int?, val duration: Double, val created: Long, val key: SongKey?,
    ) {
        fun lasts(seconds: Double): Boolean = kotlin.math.abs(duration - seconds) <= SAME_SONG_DURATION_SECONDS
    }

    private fun knownSong(row: Db.Row): KnownSong {
        val title = row.string("title"); val artist = row.string("artist"); val album = row.string("album")
        val trackNo = row.intOrNull("track_no"); val discNo = row.intOrNull("disc_no")
        return KnownSong(row.string("id"), row.string("path"), title, artist, album, row.string("album_id"), row.string("mbz_album_id"), trackNo, discNo,
            row.double("duration"), row.long("created"), songKey(title, artist, album, discNo, trackNo))
    }

    private fun Db.Session.songAt(path: String): KnownSong? = single("SELECT $SONG_COLUMNS FROM track WHERE path = ?", path, map = ::knownSong)

    private fun Db.Session.songsIn(folder: String): List<KnownSong> =
        query("SELECT $SONG_COLUMNS FROM track WHERE folder_id = 1 AND parent_dir = ?", folder, map = ::knownSong)

    /** [songs] is the vanished song each new file replaces, by path. [settled] is every song a new file could be, taken or not. */
    private class Replacements(val songs: Map<String, KnownSong>, val settled: Set<String>)

    /**
     * Pairs new files with vanished songs that have the same tags. A song's own folder comes before
     * any other, and there songs that went in this scan come before remembered ones, so an old entry
     * never stands in the way of an ordinary replacement. In its folder a file of the same length is
     * tried before one of any length, because a bad copy can have a wrong one; the latter only when
     * no copy stays in the folder ([staying]). Elsewhere the length has to agree. Each side must match
     * exactly one on the other, so the order files are read in never decides and nothing is guessed.
     * A vanished song whose audio is among the read files moved, and a file with the audio of a song
     * that is away ([owners]) is that song coming back; neither takes part.
     */
    private fun replacements(gone: List<KnownSong>, remembered: List<KnownSong>, arrivals: List<TrackInfo>, fingerprints: Map<String, String>, live: Set<String>, staying: (String) -> Set<SongKey>, owners: (String) -> List<String>): Replacements {
        val taken = HashMap<String, KnownSong>()
        val settled = HashSet<String>()
        if (gone.isEmpty() && remembered.isEmpty() || arrivals.isEmpty()) return Replacements(taken, settled)
        val known = fingerprints.values.toSet().associateWith(owners)
        val moved = known.values.flatten().toSet()
        val candidates = arrivals.filter { file -> known.getValue(fingerprints.getValue(file.path)).all { it in live } }.groupBy { it.songKey() }
        val placed = HashSet<String>()
        fun pair(vanished: List<KnownSong>, matches: (KnownSong, TrackInfo) -> Boolean) {
            for ((key, songs) in vanished.filter { it.id !in moved && it.id !in settled }.groupBy { it.key }) {
                val files = candidates[key ?: continue]?.filter { it.path !in placed } ?: continue
                val pairs = songs.flatMap { song -> files.filter { matches(song, it) }.map { song to it } }
                val perSong = pairs.groupingBy { it.first.id }.eachCount()
                val perFile = pairs.groupingBy { it.second.path }.eachCount()
                for ((song, file) in pairs) if (perSong[song.id] == 1 && perFile[file.path] == 1) taken[file.path] = song
                settled += perSong.keys
                placed += perFile.keys
            }
        }
        val copies = HashMap<String, Set<SongKey>>()
        for (vanished in listOf(gone, remembered)) {
            pair(vanished) { song, file -> song.path.folder() == file.path.folder() && song.lasts(file.duration) }
            pair(vanished) { song, file ->
                val folder = song.path.folder()
                folder == file.path.folder() && song.key?.numbered == false && song.key !in copies.getOrPut(folder) { staying(folder) }
            }
        }
        for (vanished in listOf(gone, remembered)) pair(vanished) { song, file -> song.key?.numbered == false && song.lasts(file.duration) }
        return Replacements(taken, settled)
    }

    /**
     * Keeps what is needed to know a vanished song again, so that a file arriving in a later scan can
     * be it. Every song is kept, since a client may hold any id, except one whose folder has another
     * copy of it, of the same length, already. An entry goes when its id is back, when a new file could have been it
     * (the next one would be no more certain) and after [REMEMBER_VANISHED_MILLIS].
     */
    private fun Db.Session.rememberVanished(vanished: List<KnownSong>, settled: Set<String>, availabilityChanged: List<String>, now: Long) {
        for ((folder, songs) in vanished.groupBy { it.path.folder() }) {
            val here = songsIn(folder).filter { it.key != null }
            batch("INSERT OR REPLACE INTO track_vanished_v1($SONG_COLUMNS,gone) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", songs.filter { song -> here.none { it.key == song.key && it.lasts(song.duration) } }.map {
                listOf(it.id, it.path, it.title, it.artist, it.album, it.albumId, it.release, it.trackNo, it.discNo, it.duration, it.created, now)
            })
        }
        // A song disappearing or coming back changes playlist counts, durations, ETags, and queues.
        if (availabilityChanged.isNotEmpty()) live {
            val hasPlaylists = long("SELECT EXISTS(SELECT 1 FROM playlist_track)") > 0
            val hasQueue = long("SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name='api_queue_entry'") > 0 &&
                long("SELECT EXISTS(SELECT 1 FROM api_queue_entry)") > 0
            if (hasPlaylists || hasQueue) {
                val playlists = LinkedHashSet<String>()
                val queueUsers = LinkedHashSet<String>()
                availabilityChanged.chunked(500).forEach { chunk ->
                    val marks = chunk.joinToString(",") { "?" }
                    val args = chunk.toTypedArray()
                    if (hasPlaylists) query("SELECT DISTINCT playlist_id FROM playlist_track WHERE track_id IN ($marks)", *args) { playlists.add(it.string("playlist_id")) }
                    if (hasQueue) query("SELECT DISTINCT user_id FROM api_queue_entry WHERE item_id IN ($marks)", *args) { queueUsers.add(it.string("user_id")) }
                }
                playlists.chunked(500).forEach { chunk ->
                    execute("UPDATE playlist SET changed = MAX(changed + 1, ?) WHERE id IN (${chunk.joinToString(",") { "?" }})", now, *chunk.toTypedArray())
                }
                queueUsers.forEach { user -> execute("INSERT INTO api_journal(type,id,user_id,op,at) VALUES('queue','queue',?,'upsert',?)", user, now) }
            }
        }
        batch("DELETE FROM track_vanished_v1 WHERE id=?", settled.map { listOf(it) })
        execute("DELETE FROM track_vanished_v1 WHERE gone < ? OR id IN (SELECT id FROM track)", now - REMEMBER_VANISHED_MILLIS)
    }

    /** A group with no credits may just be away. Only a surviving group can have outgrown a key. */
    private fun Db.Session.retireUnusedKeys() {
        fun retire(type: String, current: (String) -> Set<String>) {
            val groups = query("SELECT id FROM api_group_identity WHERE type=? GROUP BY id HAVING COUNT(*)>1", type) { it.string("id") }
            for (id in groups) {
                val used = current(id)
                if (used.isEmpty()) continue
                val keys = query("SELECT key FROM api_group_identity WHERE type=? AND id=?", type, id) { it.string("key") }
                batch("DELETE FROM api_group_identity WHERE type=? AND key=?", (keys - used).map { listOf(type, it) })
            }
        }
        retire("artist") { id ->
            query("SELECT DISTINCT name FROM track_artist WHERE artist_id=?", id) { TrackInfo.artistId(it.string("name")) }.toSet()
        }
        retire("album") { id ->
            query("SELECT t.*,c.inherited FROM track t LEFT JOIN track_album_credit c ON c.track_id=t.id WHERE t.album_id=?", id) { it.albumKey() }.toSet()
        }
    }

    private fun Db.Session.groupsOutdated() = string("SELECT value FROM meta WHERE key=?", GROUPS) !=
        string("SELECT value FROM meta WHERE key='discover_scan_stamp'").orEmpty()

    private fun Db.Row.albumKey(): String = stringOrNull("mbz_album_id")?.takeIf(String::isNotEmpty)?.let { TrackInfo.releaseAlbumId(it) }
        ?: if (bool("compilation") && bool("inherited") || string("album") == UNKNOWN_ALBUM && string("album_artist") == UNKNOWN_ARTIST)
            TrackInfo.folderAlbumId(string("parent_dir"), string("album"))
        else TrackInfo.namedAlbumId(string("album_artist").split(TrackInfo.DISPLAY_JOIN), string("album"))

    private fun Db.Session.regroupAlbums(relationships: Relationships) {
        val albums = query("""SELECT t.id,t.album_id,t.album,t.album_artist,t.mbz_album_id,t.compilation,t.parent_dir,c.inherited
            FROM track t LEFT JOIN track_album_credit c ON c.track_id=t.id WHERE album_id IN (SELECT album_id FROM track WHERE COALESCE(mbz_album_id,'')=''
            AND (mbz_artist_id IS NOT NULL OR mbz_album_artist_id IS NOT NULL OR length(CAST(album_artist AS BLOB))<>length(album_artist)
                OR (album=? AND album_artist=?)))""", UNKNOWN_ALBUM, UNKNOWN_ARTIST) {
            Triple(it.string("id"), it.string("album_id"), it.albumKey())
        }
        // Most albums just acquire a more precise key. Leave their songs and revisions alone.
        for ((old, songs) in albums.groupBy { it.second }) {
            val key = songs.map { it.third }.distinct().singleOrNull() ?: continue
            execute("INSERT OR IGNORE INTO api_group_identity VALUES('album',?,?)", key, old)
        }
        retireUnusedKeys()
        for ((track, old, key) in albums) {
            val next = string("SELECT id FROM api_group_identity WHERE type='album' AND key=?", key) ?: "new:$key"
            if (next != old) {
                relationships.song(track)
                relationships.album(next)
                execute("UPDATE track SET album_id=? WHERE id=?", next, track)
            }
        }
    }

    // Older rows do not say whether the performer was copied into the album credit.
    // Only ambiguous folders need a tag read, outside the write and without fingerprinting.
    private fun Scan.albumCredits(probed: List<TrackInfo>): List<List<Any>> {
        val titles = probed.filter { it.inheritsArtist && it.album != UNKNOWN_ALBUM }.mapTo(HashSet()) { it.parentDir to it.album }
        val unknown = db.read {
            if (regroupOld && groupsOutdated()) query("""SELECT parent_dir,album FROM track WHERE album_artist=artist AND artist<>? AND compilation=0
                AND album<>? AND mbz_album_id IS NULL AND mbz_album_artist_id IS NULL
                GROUP BY parent_dir,album HAVING COUNT(DISTINCT artist)>1""", UNKNOWN_ARTIST, UNKNOWN_ALBUM) {
                titles.add(it.string("parent_dir") to it.string("album"))
            }
            titles.flatMap { (dir, title) ->
                query("""SELECT t.id,t.path FROM track t LEFT JOIN track_album_credit c ON c.track_id=t.id
                    WHERE t.folder_id=1 AND t.parent_dir=? AND t.album=? AND c.track_id IS NULL AND t.artist=t.album_artist AND t.artist<>?
                    AND t.compilation=0 AND t.mbz_album_id IS NULL AND t.mbz_album_artist_id IS NULL""", dir, title, UNKNOWN_ARTIST) {
                    it.string("id") to it.string("path")
                }
            }
        }
        val read = probed.mapTo(HashSet()) { it.path }
        return unknown.mapNotNull { (id, path) ->
            if (path in read) return@mapNotNull null
            val file = if (path in present) com.legitimateapps.dulcet.server.musicFile(root, root.resolve(path)) else null
            val tags = file?.let { runCatching { probe.probe(it) }.getOrNull() }
            if (tags == null) {
                creditsDeferred = true
                null
            } else listOf(TrackInfo.inheritsArtist(tags), id)
        }
    }

    private fun Db.Session.inferCompilations(relationships: Relationships) {
        val various by lazy { groupId("artist", TrackInfo.artistId(VARIOUS_ARTISTS)) }
        // Conflicting numbers on the same disc undo the inference, even when they
        // arrive in a later part. A missing number says nothing either way.
        val changes = query("""WITH mixes AS (
                SELECT parent_dir,album FROM track_album_credit c JOIN track t ON t.id=c.track_id
                WHERE c.inherited=1 GROUP BY parent_dir,album
                HAVING COUNT(DISTINCT artist_id)>1 AND COUNT(track_no)=COUNT(DISTINCT COALESCE(disc_no,1)||'/'||track_no)
            )
            SELECT t.* FROM track_album_credit c JOIN track t ON t.id=c.track_id
            LEFT JOIN mixes m ON t.parent_dir=m.parent_dir AND t.album=m.album
            WHERE c.inherited=1 AND t.compilation<>(m.album IS NOT NULL)""") {
            val mix = !it.bool("compilation")
            val name = if (mix) VARIOUS_ARTISTS else it.string("artist")
            val key = if (mix) TrackInfo.folderAlbumId(it.string("parent_dir"), it.string("album"))
                else TrackInfo.namedAlbumId(it.string("artist").split(TrackInfo.DISPLAY_JOIN), it.string("album"))
            val search = fold(listOf(it.string("title"), it.string("album"), it.string("artist"), name).joinToString(" "))
            AlbumChange(it.string("id"), key, name, it.string("artist_id"), mix, search)
        }
        for ((track, key, name, artist, mix, search) in changes) {
            val next = string("SELECT id FROM api_group_identity WHERE type='album' AND key=?", key) ?: "new:$key"
            val credit = if (mix) various else artist
            relationships.song(track)
            relationships.album(next)
            relationships.artist(credit)
            execute("UPDATE track SET album_id=?,album_artist=?,album_artist_id=?,compilation=?,search=? WHERE id=?", next, name, credit, mix, search, track)
            execute("DELETE FROM track_artist WHERE track_id=? AND role='albumartist'", track)
            if (mix) execute("INSERT INTO track_artist VALUES(?,'albumartist',?,?,0)", track, credit, name)
            else execute("INSERT INTO track_artist SELECT track_id,'albumartist',artist_id,name,position FROM track_artist WHERE track_id=? AND role='artist'", track)
        }
    }

    private data class AlbumChange(val track: String, val key: String, val name: String, val artist: String, val mix: Boolean, val search: String)

    private fun Db.Session.groupId(type: String, key: String): String {
        val known = string("SELECT id FROM api_group_identity WHERE type=? AND key=?",type,key)
        if (known != null) return known
        val id = java.util.UUID.randomUUID().toString()
        execute("INSERT INTO api_group_identity VALUES(?,?,?)",type,key,id)
        return id
    }

    private fun Db.Session.recordReplacement(type: String,id: String,next: List<String>,reason: String,at:Long) {
        if (reason == "split") execute("DELETE FROM api_group_identity WHERE type=? AND id=?",type,id)
        val replacements = kotlinx.serialization.json.JsonArray(next.map(::JsonPrimitive)).toString()
        execute("INSERT INTO api_identity(type,id,reason,replaced_by,deleted_at) VALUES(?,?,?,?,?) ON CONFLICT(type,id) DO UPDATE SET reason=excluded.reason,replaced_by=excluded.replaced_by,deleted_at=excluded.deleted_at",type,id,reason,replacements,at)
        execute("INSERT INTO api_journal(type,id,op,at,reason,replaced_by) VALUES(?,?,'delete',?,?,?)",type,id,at,reason,replacements)
    }

    private class FileEntry(val relative: String, val parent: String, val mtime: Long, val size: Long, val sidecar: String?) {
        val name get() = relative.substringAfterLast('/')
    }

    private fun walk(root: Path, directory: Path, folderArt: MutableMap<String, String>, mixesRoot: Path?, missing: MissingSongs): Sequence<FileEntry> = sequence {
        missing.entering(directory)
        val children = Files.list(directory).use { stream -> stream.map { it.name }.sorted().toList() }
        val relativeDir = root.relativize(directory).toString().replace('\\', '/')
        val names = HashMap<String, String>()
        for (name in children) {
            val lower = name.lowercase()
            if ((lower in ART_NAMES || lower.substringAfterLast('.') in LYRICS_SIDECARS) &&
                com.legitimateapps.dulcet.server.musicFile(root, directory.resolve(name)) != null) names[lower] = name
        }
        folderArt[relativeDir] = ART_NAMES.firstNotNullOfOrNull { names[it] }.orEmpty()
        fun relative(name: String) = if (relativeDir.isEmpty()) name else "$relativeDir/$name"
        for (name in children) {
            if (name.startsWith(".")) continue
            val child = directory.resolve(name)
            if (child.isDirectory()) {
                if (!Files.isSymbolicLink(child) && child != mixesRoot) yieldAll(walk(root, child, folderArt, mixesRoot, missing))
                continue
            }
            if (name.substringAfterLast('.', "").lowercase() !in TrackInfo.AUDIO_SUFFIXES) continue
            val attributes = try {
                Files.readAttributes(com.legitimateapps.dulcet.server.musicFile(root, child) ?: continue, java.nio.file.attribute.BasicFileAttributes::class.java)
            } catch (_: Exception) {
                continue
            }
            val base = name.substringBeforeLast('.').lowercase()
            val sidecar = LYRICS_SIDECARS.firstNotNullOfOrNull { names["$base.$it"] }?.let(::relative)
            yield(FileEntry(relative(name), relativeDir, attributes.lastModifiedTime().toMillis(), attributes.size(), sidecar))
        }
    }

    private fun Db.Session.insertTrack(id: String, t: TrackInfo, created: Long, updated: Long) {
        execute(
            """INSERT INTO track(measurement_key, id, path, folder_id, parent_dir, mtime, size, title, sort_title, title_order, album, album_id, artist, artist_id,
               album_artist, album_artist_id, track_no, disc_no, disc_subtitle, year, release_date, genre, duration, bitrate,
               sample_rate, channels, bit_depth, codec, suffix, content_type, compilation, mbz_track_id, mbz_recording_id,
               mbz_album_id, mbz_artist_id, mbz_album_artist_id, has_embedded_art, lyrics_sidecar, embedded_lyrics, comment, bpm,
               rg_track_gain, rg_track_peak, rg_album_gain, rg_album_peak, created, updated, search, mbz_release_group_id, mbz_artist_ids, mbz_album_artist_ids)
               VALUES (lower(hex(randomblob(16))),?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
            id, t.path, 1, t.parentDir, t.mtime, t.size, t.title, t.sortTitle, catalogSortKey(t.title), t.album, t.albumId, t.artistDisplay, t.artists.first().id,
            t.albumArtistDisplay, t.albumArtists.first().id, t.trackNo, t.discNo, t.discSubtitle, t.year, t.releaseDate, t.genres.firstOrNull(),
            t.duration, t.bitRate, t.sampleRate, t.channels, t.bitDepth, t.codec, t.suffix, t.contentType, t.compilation, t.mbzTrackId,
            t.mbzRecordingId, t.mbzAlbumId, t.mbzArtistId, t.mbzAlbumArtistId, t.hasEmbeddedArt, t.lyricsSidecar,
            t.embeddedLyrics.takeIf { it.isNotEmpty() }?.let { map -> JsonObject(map.mapValues { JsonPrimitive(it.value) }).toString() },
            t.comment, t.bpm, t.rgTrackGain, t.rgTrackPeak, t.rgAlbumGain, t.rgAlbumPeak, created, updated, t.searchText(), t.mbzReleaseGroupId,
            t.mbzArtistIds, t.mbzAlbumArtistIds,
        )
        if (t.mbzAlbumId == null && !t.compilation && t.album != UNKNOWN_ALBUM && t.albumArtistDisplay == t.artistDisplay && t.artistDisplay != UNKNOWN_ARTIST)
            execute("INSERT INTO track_album_credit VALUES(?,?)", id, t.inheritsArtist)
        t.artists.forEachIndexed { index, credit -> execute("INSERT OR IGNORE INTO track_artist VALUES (?,?,?,?,?)", id, "artist", credit.id, credit.name, index) }
        t.albumArtists.forEachIndexed { index, credit -> execute("INSERT OR IGNORE INTO track_artist VALUES (?,?,?,?,?)", id, "albumartist", credit.id, credit.name, index) }
        t.composers.forEachIndexed { index, credit -> execute("INSERT OR IGNORE INTO track_artist VALUES (?,?,?,?,?)", id, "composer", credit.id, credit.name, index) }
        t.genres.forEach { execute("INSERT OR IGNORE INTO track_genre VALUES (?,?)", id, it) }
    }

    /** Reconcile aggregates without deleting/reinserting unchanged identities and their journal. */
    private fun Db.Session.regroup(folderArt: Map<String, String>, relationships: Relationships, confirmed: Map<String, String>, changedPictures: (String) -> Boolean, picturesKnown: Boolean, root: Path, identity: (String) -> String, now: Long) {
        fun upsert(table: String, columns: List<String>, values: List<Any?>): Boolean {
            val fields = columns.drop(1)
            return execute("INSERT INTO $table (${columns.joinToString()}) VALUES (${columns.joinToString { "?" }}) " +
                "ON CONFLICT(id) DO UPDATE SET ${fields.joinToString { "$it=excluded.$it" }} " +
                "WHERE ${fields.joinToString(" OR ") { "$table.$it IS NOT excluded.$it" }}", *values.toTypedArray()) > 0
        }
        val sourceStampsBeforeEmbedded = sourceStamps(EMBEDDED_ART_SOURCES)
        val sourceStampsBeforeArtist = sourceStamps(ARTIST_ART_SOURCES)
        val changedAlbums = mutableSetOf<String>()
        val repicturedAlbums = mutableSetOf<String>()
        val changedArtists = mutableSetOf<String>()
        data class AlbumAcc(
            val id: String, val name: String, val albumArtist: String, val artistId: String, var year: Int?, var genre: String?,
            var compilation: Boolean, var count: Int, var duration: Double, var size: Long, var created: Long, var mbz: String?,
            var artTrack: String?, var folderArt: String?, val dirs: MutableSet<String>,
        )
        val albums = LinkedHashMap<String, AlbumAcc>()
        query("SELECT id, album_id, album, album_artist, album_artist_id, year, genre, compilation, duration, size, created, mbz_album_id, has_embedded_art, parent_dir FROM track ORDER BY disc_no, track_no, path") { row ->
            val albumId = row.string("album_id")
            val acc = albums.getOrPut(albumId) {
                AlbumAcc(albumId, row.string("album"), row.string("album_artist"), row.string("album_artist_id"), null, null, false, 0, 0.0, 0, Long.MAX_VALUE, null, null, null, LinkedHashSet())
            }
            acc.count++
            acc.duration += row.double("duration")
            acc.size += row.long("size")
            acc.created = minOf(acc.created, row.long("created"))
            acc.year = acc.year ?: row.intOrNull("year")
            acc.genre = acc.genre ?: row.stringOrNull("genre")
            acc.compilation = acc.compilation || row.bool("compilation")
            acc.mbz = acc.mbz ?: row.stringOrNull("mbz_album_id")
            if (acc.artTrack == null && row.bool("has_embedded_art")) acc.artTrack = row.string("id")
            acc.dirs.add(row.string("parent_dir"))
        }
        for (album in albums.values) {
            fun artIn(dir: String): String? = folderArt[dir]?.takeIf(String::isNotEmpty)?.let { if (dir.isEmpty()) it else "$dir/$it" }
            // A multi-disc album keeps its cover one level up ("Album/cover.jpg" over "Album/Disc 1").
            album.folderArt = album.dirs.firstNotNullOfOrNull { dir -> artIn(dir) ?: dir.takeIf { '/' in it }?.let { artIn(it.substringBeforeLast('/')) } }
            if (album.dirs.any { dir -> changedPictures(dir) || '/' in dir && changedPictures(dir.substringBeforeLast('/')) }) repicturedAlbums.add(album.id)
            val albumSort = sortName(album.name)
            if (upsert("album", listOf("id","name","sort_name","name_order","album_artist","artist_order","artist_id","year","genre","compilation","song_count","duration","size","created","mbz_album_id","art_track_id","folder_art","search"), listOf(
                album.id, album.name, albumSort, catalogSortKey(albumSort), album.albumArtist, catalogSortKey(album.albumArtist), album.artistId, album.year, album.genre, album.compilation,
                album.count, album.duration, album.size, album.created, album.mbz, album.artTrack, album.folderArt,
                fold("${album.name} ${album.albumArtist}"),
            ))) changedAlbums.add(album.id)
        }
        val creditsBefore = query("SELECT album_id,artist_id,name,position FROM album_artist") { (it.string("album_id") to it.string("artist_id")) to (it.string("name") to it.int("position")) }.toMap()
        val credits = query("""SELECT t.album_id,ta.artist_id,ta.name,MIN(ta.position) AS position FROM track_artist ta JOIN track t ON t.id=ta.track_id
            WHERE ta.role='albumartist' GROUP BY t.album_id,ta.artist_id""") { (it.string("album_id") to it.string("artist_id")) to (it.string("name") to it.int("position")) }.toMap()
        val creditsGone = creditsBefore.keys - credits.keys
        val creditsNew = credits.filter { creditsBefore[it.key] != it.value }
        for ((album, artist) in creditsGone + creditsNew.keys) { relationships.album(album); relationships.artist(artist) }
        batch("DELETE FROM album_artist WHERE album_id=? AND artist_id=?", creditsGone.map { it.toList() })
        batch("INSERT INTO album_artist(album_id,artist_id,name,position) VALUES(?,?,?,?) ON CONFLICT(album_id,artist_id) DO UPDATE SET name=excluded.name,position=excluded.position",
            creditsNew.map { (key, credit) -> listOf(key.first, key.second, credit.first, credit.second) })
        batch("DELETE FROM album WHERE id=?", query("SELECT id FROM album") { it.string("id") }.filter { it !in albums }.map { listOf(it) })
        // Artists are everyone credited as an album artist or a track artist.
        data class ArtistAcc(val id: String, var name: String, var mbz: String?, val albums: MutableSet<String>, var songs: Int)
        val artists = LinkedHashMap<String, ArtistAcc>()
        val adding = long("SELECT EXISTS(SELECT 1 FROM sqlite_temp_master WHERE name='other_credits')") != 0L
        val outside = HashMap<String, Int>()
        if (adding) query("SELECT * FROM other_credits WHERE songs>0 OR albums>0") {
            val id = it.string("id")
            artists[id] = ArtistAcc(id, it.string("name"), it.stringOrNull("mbz_artist_id"), HashSet(), it.int("songs"))
            outside[id] = it.int("albums")
        }
        // An artist takes a MusicBrainz id only from a tag that pairs ids with credits one to one (TrackInfo.creditMbid).
        query("""SELECT ta.artist_id, ta.name, ta.role, ta.position, t.album_id, t.id AS track_id, t.mbz_artist_id, t.mbz_album_artist_id,
            t.mbz_artist_ids, t.mbz_album_artist_ids, (SELECT COUNT(*) FROM track_artist c WHERE c.track_id = ta.track_id AND c.role = ta.role) AS credits
            FROM track_artist ta JOIN track t ON t.id = ta.track_id WHERE ta.role IN ('artist', 'albumartist')""") { row ->
            val acc = artists.getOrPut(row.string("artist_id")) { ArtistAcc(row.string("artist_id"), row.string("name"), null, HashSet(), 0) }
            val position = row.int("position"); val credits = row.int("credits")
            if (row.string("role") == "albumartist") {
                acc.albums.add(row.string("album_id"))
                acc.mbz = acc.mbz ?: TrackInfo.creditMbid(row.stringOrNull("mbz_album_artist_ids"), row.stringOrNull("mbz_album_artist_id"), position, credits)
            } else {
                acc.songs++
                acc.mbz = acc.mbz ?: TrackInfo.creditMbid(row.stringOrNull("mbz_artist_ids"), row.stringOrNull("mbz_artist_id"), position, credits)
            }
        }
        for (artist in artists.values) {
            val artistSort = sortName(artist.name)
            if (upsert("artist", listOf("id","name","sort_name","name_order","mbz_artist_id","album_count","song_count","search"), listOf(
                artist.id, artist.name, artistSort, catalogSortKey(artistSort), confirmed[artist.id] ?: artist.mbz, artist.albums.size + (outside[artist.id] ?: 0), artist.songs, fold(artist.name),
            ))) changedArtists.add(artist.id)
        }
        batch("DELETE FROM artist WHERE id=?", query("SELECT id FROM artist") { it.string("id") }.filter { it !in artists }.map { listOf(it) })
        val embeddedSources = embeddedArtSources(identity)
        val changedEmbedded = embeddedSources.keys.filter { picturesKnown && sourceStampsBeforeEmbedded[it] != embeddedSources[it] }.toSet()
        val embeddedAlbums = query("SELECT id,album_id FROM track WHERE has_embedded_art=1") {
            it.string("id") to it.string("album_id")
        }.filter { it.first in changedEmbedded }.map { it.second }.toSet() + repicturedAlbums
        val inheritedArtists = query("SELECT artist_id,album_id FROM album_artist") {
            it.string("artist_id") to it.string("album_id")
        }.filter { it.second in embeddedAlbums }.map { it.first }.toSet()
        val artistSources = artistArtSources(root, identity)
        val changedArtistArt = artistSources.keys.filter { picturesKnown && sourceStampsBeforeArtist[it] != artistSources[it] }.toSet()
        // Embedded edits can retain the track's size and mtime. Notify artwork consumers without
        // changing the tag reread policy. A song without a picture of its own shows its album's,
        // so a changed folder picture changes the album's songs too.
        val repicturedTracks = query("SELECT id,album_id FROM track") { it.string("id") to it.string("album_id") }
            .filter { it.second in repicturedAlbums }.map { it.first }
        for (id in changedEmbedded + repicturedTracks)
            execute("INSERT INTO api_journal(type,id,op,at) VALUES('track',?,'upsert',?)",id,now)
        saveSourceStamps(EMBEDDED_ART_SOURCES, if (adding) sourceStampsBeforeEmbedded + embeddedSources else embeddedSources)
        saveSourceStamps(ARTIST_ART_SOURCES, if (adding) sourceStampsBeforeArtist + artistSources else artistSources)
        // Scalar upserts already journal themselves. Membership and artwork changes still need
        // one upsert, without synthetic tombstones.
        for ((type, id) in ((embeddedAlbums + relationships.changedAlbums()).filter { it in albums } - changedAlbums).map { "album" to it } +
            ((changedArtistArt + inheritedArtists + relationships.changedArtists()).filter { it in artists } - changedArtists).map { "artist" to it })
            execute("INSERT INTO api_journal(type,id,op,at) VALUES(?,?,'upsert',?)",type,id,now)
    }

    private class Pictures(val scan: String, val folders: Map<String, String>, val artists: Map<String, String>)
    @Volatile private var pictures: Pictures? = null

    // The scan writes both maps and its new id in the same transaction.
    private fun pictures(): Pictures? = db.read {
        val scan = string("SELECT value FROM meta WHERE key='discover_scan_stamp'") ?: return@read null
        pictures?.takeIf { it.scan == scan } ?: Pictures(scan, sourceStamps(FOLDER_ART_SOURCES), sourceStamps(ARTIST_ART_SOURCES)).also { pictures = it }
    }

    internal fun folderPicture(path: String): String? = pictures()?.folders?.get(path.substringBeforeLast('/', ""))
        ?.takeIf { it.substringBeforeLast(':') == path.substringAfterLast('/') }?.substringAfterLast(':')

    internal fun artistPicture(artist: String, folder: String): String? = pictures()?.artists?.get(artist)
        ?.lineSequence()?.firstOrNull { it.substringBeforeLast(':') == folder }?.substringAfterLast(':')

    internal fun pictureFiles(): Set<String> = db.read {
        val stamps = sourceStamps(FOLDER_ART_SOURCES).values.mapTo(HashSet()) { it.substringAfterLast(':') }
        sourceStamps(ARTIST_ART_SOURCES).values.forEach { sources ->
            sources.lineSequence().mapTo(stamps) { it.substringAfterLast(':') }
        }
        stamps
    }

    private fun Db.Session.sourceStamps(key: String): Map<String, String> = string("SELECT value FROM meta WHERE key=?",key)
        ?.let { kotlinx.serialization.json.Json.parseToJsonElement(it) as JsonObject }
        ?.mapValues { (_,value) -> (value as JsonPrimitive).content }.orEmpty()

    private fun Db.Session.saveSourceStamps(key: String, sources: Map<String, String>) {
        execute("INSERT INTO meta(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value WHERE value IS NOT excluded.value",
            key,JsonObject(sources.mapValues { JsonPrimitive(it.value) }).toString())
    }

    private fun Db.Session.embeddedArtSources(identity: (String) -> String): Map<String, String> =
        query("SELECT id,path FROM track WHERE has_embedded_art=1") { it.string("id") to it.string("path") }
            .associate { (id,path) -> id to identity(path) }

    /** Artwork.artistSource selects the first track by id among the user's visible sources.
     * The first track per source covers every permission subset without invalidating other artists.
     * The picture is chosen by Artwork.artistFolderImage, the same choice that serves it.
     */
    private fun Db.Session.artistArtSources(root: Path, identity: (String) -> String): Map<String, String> {
        data class Candidate(val artist: String, val source: String, val directory: String)
        val candidates = query("""SELECT aa.artist_id,t.folder_id,t.parent_dir FROM track t
            JOIN album_artist aa ON aa.album_id=t.album_id ORDER BY t.id""") {
            Candidate(it.string("artist_id"),it.string("folder_id"),it.string("parent_dir"))
        }.distinctBy { it.artist to it.source }
        return candidates.groupBy { it.artist }.mapValues { (_,tracks) ->
            tracks.sortedBy { it.source }.joinToString("\n") { track ->
                val parent = track.directory.takeIf(String::isNotEmpty)?.let { root.resolve(it).parent }
                val file = com.legitimateapps.dulcet.server.media.Artwork.artistFolderImage(root, parent)
                "${track.source}:${file?.let { identity(root.relativize(it).toString()) } ?: "none"}"
            }
        }
    }

    companion object {
        private const val GROUPS = "credit_groups_v3"
        private const val MOUNTS = "music_mounts"
        // Keep format-specific baselines separate from keys an older scanner can overwrite
        // during an image rollback. Bump these versions when their identity format changes.
        private const val FOLDER_ART_STAMP = "folder_art_stamp_v3"
        internal const val FOLDER_ART_SOURCES = "folder_art_sources_v2"
        private const val EMBEDDED_ART_SOURCES = "embedded_art_sources_v2"
        private const val ARTIST_ART_SOURCES = "artist_art_sources_v2"
        /** Beyond this many files a scan is an import, and is not worked out before it is written. */
        private const val REHEARSED_CHANGES = 2_000
        private const val FIRST_PART = 100
        private const val WALKS = 3
        private val UNREADABLE_WAITS = listOf(1L, 24L, 7 * 24L).map { it * 60 * 60 * 1000 }
        private val PROBE_THREADS = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)
        val ART_NAMES = listOf("cover.jpg", "cover.jpeg", "cover.png", "folder.jpg", "folder.jpeg", "folder.png", "front.jpg", "front.jpeg", "front.png", "album.jpg", "album.png", "albumart.jpg", "albumart.png")
        val LYRICS_SIDECARS = listOf("lrc", "txt")
    }
}

private const val FIRST_IMPORT = "first_import"
private const val PARTIAL_SCAN = "partial_scan"

private fun Db.Session.finishScan() {
    execute("DELETE FROM meta WHERE key IN (?,?)", FIRST_IMPORT, PARTIAL_SCAN)
}

internal fun Db.Session.scanInProgress(): Boolean = string("SELECT value FROM meta WHERE key IN (?,?)", FIRST_IMPORT, PARTIAL_SCAN) != null

/** While this is so, a song that isn't here may only not have been read yet. */
internal fun Db.Session.firstImportGoesOn(): Boolean = string("SELECT value FROM meta WHERE key=?", FIRST_IMPORT) != null

private const val SONG_COLUMNS = "id,path,title,artist,album,album_id,mbz_album_id,track_no,disc_no,duration,created"
private val SPACES = Regex("\\s+")

/** A song nobody brought back in a year is not waited for. It is a few hundred bytes a song until then. */
private const val REMEMBER_VANISHED_MILLIS = 365L * 24 * 60 * 60 * 1000

/** How far a replaced file's length may drift and still be the same song (a re-encode or another master). */
private const val SAME_SONG_DURATION_SECONDS = 3.0
