package com.legitimateapps.dulcet.server.lyrics

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.media.artworkFileIdentity
import com.legitimateapps.dulcet.server.musicFile
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.concurrent.thread

private val tags = Regex("""<[^>]*>|\[[^]]*]""")
private val separators = Regex("""[^\p{L}\p{N}]+""")
private val apostrophes = Regex("['’]")
private fun words(text: String) = fold(text).replace(apostrophes, "").replace(separators, " ").trim()

/** One worker per server. A scan during a pass supersedes the remaining batches. */
internal class LyricsSearch(private val db: Db, private val root: Path, private val lyrics: LyricsService) {
    private val log = LoggerFactory.getLogger(javaClass)
    @Volatile private var revision = 0L
    private var running = false
    @Volatile private var closed = false

    @Synchronized fun close() {
        closed = true
        revision++
    }

    @Synchronized fun request() {
        if (closed) return
        revision++
        if (running) return
        running = true
        thread(isDaemon = true, name = "lyrics-index") {
            while (true) {
                val current = revision
                runCatching { build(current) }.onFailure { log.warn("Lyrics indexing interrupted", it) }
                synchronized(this) {
                    if (closed || current == revision) {
                        running = false
                        return@thread
                    }
                }
            }
        }
    }

    private data class Source(val id: String, val path: String?, val embedded: String?, val previous: String?)
    private data class Entry(val id: String, val stamp: String?, val lines: String = "", val tokens: String = "")
    private fun Db.Session.generation() = string("SELECT value FROM meta WHERE key='discover_scan_stamp'")

    private fun build(current: Long) {
        val start = System.nanoTime()
        val generation = db.read { generation() }
        val digest = MessageDigest.getInstance("SHA-256")
        var cursor = ""
        var writes = 0
        while (!closed && current == revision) {
            val rows = db.read {
                query("""SELECT t.id, t.lyrics_sidecar, t.embedded_lyrics, s.stamp FROM track t
                    LEFT JOIN lyric_source s ON s.track_id=t.id WHERE t.id>? AND
                    (t.lyrics_sidecar IS NOT NULL OR t.embedded_lyrics IS NOT NULL)
                    ORDER BY t.id LIMIT 128""", cursor) {
                    Source(it.string("id"), it.stringOrNull("lyrics_sidecar"), it.stringOrNull("embedded_lyrics"), it.stringOrNull("stamp"))
                }
            }
            if (rows.isEmpty()) break
            cursor = rows.last().id
            for (batch in rows.chunked(32)) {
                if (closed || current != revision) return
                val changes = batch.mapNotNull { source ->
                    val identity = source.path?.let { path ->
                        musicFile(root, root.resolve(path))?.let { runCatching { artworkFileIdentity(it) }.getOrNull() }
                    }
                    val key = listOf(source.path, identity, source.embedded).joinToString("\u0000")
                    val stamp = HexFormat.of().formatHex(digest.digest(key.toByteArray()))
                    if (stamp == source.previous) return@mapNotNull null
                    // A failed read can still yield embedded lyrics. Retry the sidecar on the next pass.
                    var readable = source.path == null || identity != null
                    val lines = lyrics.local(source.path, source.embedded) { readable = false }.flatMap { it.lines }
                        .map { it.text.replace(tags, " ").trim() }.filter(String::isNotBlank).joinToString("\n")
                    Entry(source.id, if (readable) stamp else "", lines, words(lines))
                }
                if (changes.isNotEmpty() && !save(current, generation, changes)) return
                writes += changes.size
            }
        }
        // Materialize once so deleting a batch never restarts a full catalog walk.
        if (closed || current != revision) return
        val stale = db.read {
            query("""SELECT s.track_id FROM lyric_source s LEFT JOIN track t ON t.id=s.track_id
                WHERE t.lyrics_sidecar IS NULL AND t.embedded_lyrics IS NULL""") { Entry(it.string("track_id"), null) }
        }
        for (batch in stale.chunked(32)) if (!save(current, generation, batch)) return
        log.info("Lyrics indexed: changed={} removed={} elapsedMs={}", writes, stale.size, (System.nanoTime()-start)/1_000_000)
    }

    private fun save(current: Long, expected: String?, changes: List<Entry>) = db.write {
        if (closed || current != revision || generation() != expected) return@write false
        for (entry in changes) {
            execute("DELETE FROM lyric_index WHERE rowid=(SELECT id FROM lyric_source WHERE track_id=?)", entry.id)
            if (entry.stamp == null) {
                execute("DELETE FROM lyric_source WHERE track_id=?", entry.id)
            } else {
                execute("INSERT INTO lyric_source(track_id,stamp) VALUES(?,?) ON CONFLICT(track_id) DO UPDATE SET stamp=excluded.stamp",
                    entry.id, entry.stamp)
                if (entry.tokens.isNotEmpty()) execute(
                    "INSERT INTO lyric_index(rowid,words,lines) SELECT id,?,? FROM lyric_source WHERE track_id=?",
                    entry.tokens, entry.lines, entry.id)
            }
        }
        true
    }

    private data class Hit(val id: String, val lines: String)

    fun find(raw: String, count: Int, offset: Int, visible: String): Map<String, String> {
        val phrase = words(raw)
        if (count == 0 || phrase.isEmpty() || phrase.length > 512) return emptyMap()
        val terms = phrase.split(' ')
        if (terms.size > 32) return emptyMap()
        val distinct = terms.distinct()
        val exact = "\"$phrase\""
        fun near(tokens: List<String>) = "NEAR(" + tokens.joinToString(" ") { "\"$it\"" } + ", 8)"
        val nearby = near(distinct)
        val all = distinct.joinToString(" AND ") { "\"$it\"" }
        val tiers = mutableListOf(exact)
        if (terms.size > 1) {
            tiers += "$nearby NOT $exact"
            tiers += "($all) NOT $nearby"
        }
        val hits = linkedMapOf<String, String>()
        var skip = offset
        fun candidates(match: String, limit: Int, start: Int) = db.read {
            query("""SELECT s.track_id, f.lines FROM lyric_index(?) f
                JOIN lyric_source s ON s.id=f.rowid JOIN track t ON t.id=s.track_id
                WHERE $visible ORDER BY f.rowid LIMIT ? OFFSET ?""", match, limit, start) {
                Hit(it.string("track_id"), it.string("lines"))
            }
        }
        for (match in tiers) {
            val page = candidates(match, count - hits.size, skip)
            if (page.isEmpty() && skip > 0) {
                skip -= db.read {
                    long("""SELECT count(*) FROM lyric_index(?) f JOIN lyric_source s ON s.id=f.rowid
                        JOIN track t ON t.id=s.track_id WHERE $visible""", match).toInt()
                }
            } else skip = 0
            for (hit in page) hits[hit.id] = bestLine(hit.lines, phrase, distinct).text
            if (hits.size == count) return hits
        }

        // Keep the number of NEAR expressions bounded even for long sentences.
        if (distinct.size >= 2 && skip < 256) {
            val anchors = distinct.sortedByDescending { it.length }.take(7)
            val pool = linkedMapOf<String, Hit>()
            fun collect(expression: String) {
                candidates("($expression) NOT ($all)", 256 - pool.size, 0).forEach { pool[it.id] = it }
            }
            // Prefer matching stems before considering a lone (possibly common) intact word.
            if (anchors.size <= 4 && anchors.all { it.length >= 3 }) {
                val stems = anchors.joinToString(" ") { "\"${it.take(3)}\"*" }
                collect("NEAR($stems, 8)")
            }
            val groups = mutableListOf<String>()
            for (i in anchors.indices) {
                if (anchors.size < 5) groups += near(anchors.filterIndexed { k, _ -> k != i })
                else for (j in 0 until i) groups += near(anchors.filterIndexed { k, _ -> k != i && k != j })
            }
            collect(groups.joinToString(" OR "))
            val minimum = distinct.size * 2 - if (distinct.size >= 4) 3 else 2
            pool.values.map { it.id to bestLine(it.lines, phrase, distinct, fuzzy = true) }
                .filter { it.second.score >= minimum }
                .sortedByDescending { it.second.score }.drop(skip).take(count - hits.size)
                .forEach { hits[it.first] = it.second.text }
        }
        return hits
    }

    private data class Match(val text: String, val score: Int)

    private fun bestLine(lines: String, phrase: String, terms: List<String>, fuzzy: Boolean = false): Match {
        var best = ""
        var score = -1
        for (line in lines.lineSequence()) {
            val normalized = words(line)
            if (" $phrase " in " $normalized ") return Match(line, Int.MAX_VALUE)
            val tokens = normalized.split(' ')
            var points = 0
            for (term in terms) {
                points += when {
                    term in tokens -> 2
                    fuzzy && term.length >= 3 && tokens.any { oneEdit(term, it) } -> 1
                    else -> 0
                }
            }
            if (fuzzy && terms.size <= tokens.size && tokens.windowed(terms.size).any { window ->
                    terms.indices.all { oneEdit(terms[it], window[it]) }
                }) points += 2
            else if (fuzzy && terms.size <= 3 && points <= (terms.size - 1) * 2) continue
            if (points > score) {
                score = points
                best = line
            }
        }
        return Match(best, score)
    }

    private fun oneEdit(a: String, b: String): Boolean {
        if (a.length < b.length) return oneEdit(b, a)
        if (a.length - b.length > 1) return false
        val i = b.indices.firstOrNull { a[it] != b[it] } ?: return true
        if (a.length != b.length) return a.regionMatches(i + 1, b, i, b.length - i)
        return a.regionMatches(i + 1, b, i + 1, b.length - i - 1) ||
            (i + 1 < b.length && a[i] == b[i+1] && a[i+1] == b[i] && a.regionMatches(i+2, b, i+2, b.length-i-2))
    }
}
