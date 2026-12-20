package com.legitimateapps.dulcet.server.lyrics

import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.fold
import com.legitimateapps.dulcet.server.media.artworkFileIdentity
import com.legitimateapps.dulcet.server.musicFile
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.concurrent.thread

private val tags = Regex("""<[^<>]*>|\[[^\[\]]*]""")
private val separators = Regex("""[^\p{L}\p{N}]+""")
private val apostrophes = Regex("['’]")
private fun words(text: String) = fold(text).replace(apostrophes, "").replace(separators, " ").trim()

/** Coalesce wakeups without resetting the cursor. A changed catalog generation fences writes. */
internal class LyricsSearch(private val db: Db, private val root: Path, private val lyrics: LyricsService) {
    private val log = LoggerFactory.getLogger(javaClass)
    private var pending = false
    @Volatile private var worker: Thread? = null
    @Volatile private var closed = false
    @Volatile private var failure: Throwable? = null

    @Synchronized fun close() { closed = true }

    fun awaitIdle() {
        worker?.join()
        failure?.let { throw IllegalStateException("Lyrics indexing failed", it) }
    }

    @Synchronized fun request() {
        if (closed) return
        pending = true
        if (worker != null) return
        worker = thread(isDaemon = true, name = "lyrics-index") {
            while (true) {
                synchronized(this) {
                    if (closed || !pending) {
                        worker = null
                        return@thread
                    }
                    pending = false
                }
                failure = runCatching { build() }.onFailure { log.warn("Lyrics indexing interrupted", it) }.exceptionOrNull()
            }
        }
    }

    fun epoch() = db.read { string("SELECT value FROM meta WHERE key='lyric_epoch'") }

    private fun identity(path: String?): String? {
        if (path == null) return "embedded"
        return runCatching {
            val file = musicFile(root, root.resolve(path)) ?: return null
            if (Files.size(file) > MAX_LYRIC_BYTES) "oversized" else artworkFileIdentity(file)
        }.getOrNull()
    }

    // Bound expanded text independently of file size. LRC can attach thousands of times to one body.
    private fun render(sources: List<LyricsText>): String = buildString {
        var bytes = 0
        for (source in sources) {
            val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<String, Boolean>())
            for (line in source.lines.take(4096)) {
                if (!seen.add(line.text)) continue
                val text = line.text.take(2048).replace(tags, " ").trim()
                if (text.isEmpty()) continue
                bytes += text.toByteArray().size + 1
                if (bytes > 65536) return@buildString
                if (isNotEmpty()) append('\n')
                append(text)
            }
        }
    }

    private data class Source(val id: String, val path: String?, val embedded: String?, val previous: String?)
    private data class Entry(val id: String, val stamp: String, val lines: String, val tokens: String)
    private fun Db.Session.generation() = string("SELECT value FROM meta WHERE key='discover_scan_stamp'")

    private fun build() {
        val start = System.nanoTime()
        val generation = db.read { generation() to epoch() }
        val digest = MessageDigest.getInstance("SHA-256")
        var cursor = ""
        var writes = 0
        while (!closed) {
            val rows = db.read {
                query("""SELECT t.id, t.lyrics_sidecar,
                    CASE WHEN length(CAST(t.embedded_lyrics AS BLOB)) <= $MAX_LYRIC_BYTES
                        THEN t.embedded_lyrics END AS embedded_lyrics, s.stamp FROM track t
                    LEFT JOIN lyric_source s ON s.track_id=t.id WHERE t.id>? AND
                    (t.lyrics_sidecar IS NOT NULL OR t.embedded_lyrics IS NOT NULL)
                    ORDER BY t.id LIMIT 32""", cursor) {
                    Source(it.string("id"), it.stringOrNull("lyrics_sidecar"), it.stringOrNull("embedded_lyrics"), it.stringOrNull("stamp"))
                }
            }
            if (rows.isEmpty()) break
            cursor = rows.last().id
            if (closed) return
            val changes = rows.mapNotNull { source ->
                val identity = identity(source.path)
                val key = listOf(source.path, identity, source.embedded).joinToString("\u0000")
                val stamp = "$identity:" + HexFormat.of().formatHex(digest.digest(key.toByteArray()))
                if (stamp == source.previous) return@mapNotNull null
                // A failed read can still yield embedded lyrics. Retry the sidecar on the next pass.
                var readable = source.path == null || identity != null
                val lines = try {
                    val sidecar = source.path.takeIf { readable && identity != "oversized" }
                    render(lyrics.local(sidecar, source.embedded, indexing = true) { readable = false })
                } catch (_: Exception) {
                    readable = false
                    ""
                }
                val tokens = words(lines)
                Entry(source.id, if (readable) stamp else "", lines,
                    tokens.takeIf { it.toByteArray().size <= 128 * 1024 }.orEmpty())
            }
            if (changes.isNotEmpty() && !save(generation, changes)) return
            writes += changes.size
        }
        log.info("Lyrics indexed: changed={} elapsedMs={}", writes, (System.nanoTime() - start) / 1_000_000)
    }

    private fun save(expected: Pair<String?, String?>, changes: List<Entry>) = db.write {
        if (closed || generation() != expected.first || epoch() != expected.second) return@write false
        for (entry in changes) {
            execute("DELETE FROM lyric_index WHERE rowid=(SELECT id FROM lyric_source WHERE track_id=?)", entry.id)
            execute("INSERT INTO lyric_source(track_id,stamp) VALUES(?,?) ON CONFLICT(track_id) DO UPDATE SET stamp=excluded.stamp",
                entry.id, entry.stamp)
            if (entry.tokens.isNotEmpty()) execute(
                "INSERT INTO lyric_index(rowid,words,lines) SELECT id,?,? FROM lyric_source WHERE track_id=?",
                entry.tokens, entry.lines, entry.id)
        }
        true
    }

    private data class Hit(val id: String, val lines: String, val stamp: String)

    fun find(raw: String, count: Int, offset: Int, visible: String): Map<String, String> {
        if (count !in 1..100 || offset !in 0..500 || raw.length > 1024) return emptyMap()
        val phrase = words(raw)
        if (phrase.isEmpty() || phrase.length > 512) return emptyMap()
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
        val stamps = mutableMapOf<String, String>()
        var skip = offset
        // Read through each tier just once, leaving skipped lyric bodies in SQLite.
        fun candidates(match: String, limit: Int) = db.read {
            query("""SELECT s.track_id, f.lines, s.stamp FROM lyric_index(?) f
                JOIN lyric_source s ON s.id=f.rowid JOIN track t ON t.id=s.track_id
                WHERE $visible ORDER BY f.rowid LIMIT ?""", match, limit + skip) {
                if (skip > 0) {
                    skip--
                    null
                } else Hit(it.string("track_id"), it.string("lines"), it.string("stamp"))
            }.filterNotNull()
        }
        fun currentHits(): Map<String, String> {
            if (hits.isEmpty()) return hits
            val sources = db.read {
                query("""SELECT s.track_id, s.stamp, t.lyrics_sidecar FROM lyric_source s
                    JOIN track t ON t.id=s.track_id WHERE $visible AND s.track_id IN
                    (${hits.keys.joinToString(",") { "?" }})""", *hits.keys.toTypedArray()) {
                    it.string("track_id") to (it.string("stamp") to it.stringOrNull("lyrics_sidecar"))
                }.toMap()
            }
            return hits.filterKeys { id ->
                val (stamp, path) = sources[id] ?: return@filterKeys false
                stamp == stamps[id] && (stamp.isEmpty() || stamp.substringBefore(':') == identity(path))
            }
        }
        for (match in tiers) {
            for (hit in candidates(match, count - hits.size)) {
                hits[hit.id] = bestLine(hit.lines, phrase, distinct).text
                stamps[hit.id] = hit.stamp
            }
            if (hits.size == count) return currentHits()
        }

        // Keep the number of NEAR expressions bounded even for long sentences.
        if (distinct.size >= 2 && skip < 256) {
            val anchors = distinct.sortedByDescending { it.length }.take(7)
            val fuzzySkip = skip
            skip = 0
            val pool = linkedMapOf<String, Hit>()
            fun collect(expression: String) {
                candidates("($expression) NOT ($all)", 256 - pool.size).forEach { pool[it.id] = it }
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
                .sortedByDescending { it.second.score }.drop(fuzzySkip).take(count - hits.size)
                .forEach { (id, line) ->
                    hits[id] = line.text
                    stamps[id] = pool.getValue(id).stamp
                }
        }
        return currentHits()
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
            if (fuzzy && terms.size <= tokens.size && (0..tokens.size - terms.size).any { start ->
                    terms.indices.all { oneEdit(terms[it], tokens[start + it]) }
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
