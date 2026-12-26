package com.legitimateapps.dulcet.server.lyrics

import com.legitimateapps.dulcet.server.plain
import com.legitimateapps.dulcet.server.media.RequestFiles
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

private val displayWord = Regex("""[\p{L}\p{N}][\p{L}\p{N}\p{M}'’]*""")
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
                failure = runCatching { build() }.onFailure { log.warn("Lyrics indexing interrupted: {}", it.plain()) }.exceptionOrNull()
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
        log.debug("Lyrics indexed: changed={} elapsedMs={}", writes, (System.nanoTime() - start) / 1_000_000)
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

    private data class Hit(val id: String, val lines: String, val stamp: String, val listeners: Long)

    fun find(raw: String, count: Int, offset: Int, visible: String): Map<String, String> {
        if (count !in 1..100 || offset !in 0..500 || raw.length > 1024) return emptyMap()
        val phrase = words(raw)
        if (phrase.isEmpty() || phrase.length > 512) return emptyMap()
        val terms = phrase.split(' ')
        if (terms.size > 32) return emptyMap()
        val exact = "\"$phrase\""
        val hits = linkedMapOf<String, String>()
        val stamps = mutableMapOf<String, String>()
        // The pool and tie order are independent of the requested page. Preserve exact
        // matches separately so a common fragment cannot evict them.
        fun candidates(match: String, limit: Int = POOL) = db.read {
            query("""SELECT s.track_id, f.lines, s.stamp, coalesce(p.listeners,0) AS listeners FROM lyric_index(?) f
                JOIN lyric_source s ON s.id=f.rowid JOIN track t ON t.id=s.track_id
                LEFT JOIN track_popularity p ON p.track_id=t.id
                WHERE $visible ORDER BY f.rowid LIMIT ?""", match, limit) {
                Hit(it.string("track_id"), it.string("lines"), it.string("stamp"), it.long("listeners"))
            }
        }
        fun rank(pool: List<Hit>) = pool.mapNotNull { hit ->
            bestLine(hit.lines, terms)?.let { hit to it }
        }

        val ranked = rank(candidates(exact)).toMutableList()
        if (terms.size > 1 && ranked.count { it.second.score == EXACT } < count + offset) {
            val alternatives = fragments(terms)
            val pool = candidates("(${alternatives.joinToString(" OR ")}) NOT $exact")
            // A common fragment can fill the pool before a rarer fragment
            // contributes even one hit. On overflow reserve a share for
            // each possible edit position, then fill unused slots in order.
            val reserved = if (pool.size < POOL) emptyList() else alternatives.flatMap {
                candidates("($it) NOT $exact", POOL / alternatives.size)
            }
            ranked += rank((reserved + pool).distinctBy { it.id }.take(POOL))
        }
        for ((hit, line) in ranked.sortedWith(
            compareByDescending<Pair<Hit, Match>> { it.second.score }.thenByDescending { it.second.occurrences }
                .thenByDescending { it.first.listeners }
        ).drop(offset).take(count)) {
            hits[hit.id] = line.text
            stamps[hit.id] = hit.stamp
        }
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
            stamp == stamps[id] && (stamp.isEmpty() || stamp.substringBefore(':') == checkedIdentity(path))
        }
    }

    private fun checkedIdentity(path: String?): String? {
        val files = RequestFiles.current
        if (files == null || path == null) return identity(path)
        return try { files.lyrics.get(path) { identity(path) } }
        catch (_: RequestFiles.Missing) { null }
    }

    // Removing the damaged word leaves two intact phrases. A gap of two
    // also covers a missing word beside the removed one. Bound FTS work
    // on long queries, then check every word against the original lines.
    private fun fragments(terms: List<String>): Set<String> {
        val window = terms.take(6)
        fun quote(tokens: List<String>) = tokens.joinToString(" ", "\"", "\"")
        val groups = linkedSetOf(quote(window.drop(1)), quote(window.dropLast(1)))
        if (window.size == 3) {
            // Keep a middle typo within one word. For a gap, require
            // the other two words to be adjacent.
            groups += "NEAR(${quote(window.take(1))} ${quote(window.drop(2))}, 1)"
            for (i in 1..2) groups += "NEAR(${quote(window.take(i))} ${quote(window.drop(i))}, 1)"
        } else {
            for (i in 1 until window.lastIndex) {
                groups += "NEAR(${quote(window.take(i))} ${quote(window.drop(i + 1))}, 2)"
            }
        }
        if (terms.size == 2 && terms.all { it.length >= 4 }) {
            groups += terms.joinToString(" ", "NEAR(", ", 0)") { "\"${it.take(3)}\"*" }
        }
        return groups
    }

    private companion object {
        const val POOL = 600
        const val EXACT = 4
        const val TYPO = 3
        const val MISSING = 2
        const val EXTRA = 1
    }

    private data class Match(val text: String, val score: Int, val occurrences: Int)
    private data class Span(val start: Int, val end: Int, val score: Int)

    private fun bestLine(lines: String, terms: List<String>): Match? {
        val text = lines.split('\n')
        val tokens = mutableListOf<String>()
        val lineOf = mutableListOf<Int>()
        for ((i, line) in text.withIndex()) {
            val normalized = words(line)
            if (normalized.isEmpty()) continue
            for (token in normalized.split(' ')) {
                tokens.add(token)
                lineOf.add(i)
            }
        }
        val n = terms.size
        var best: Span? = null
        var occurrences = 0
        for (start in tokens.indices) {
            fun accept(length: Int, score: Int) {
                val end = start + length - 1
                // One word per line, plus one possible omitted lyric word.
                if (lineOf[end] - lineOf[start] > n) return
                if (score == best?.score) occurrences++
                if (score > (best?.score ?: 0)) {
                    occurrences = 1
                    best = Span(start, end, score)
                }
            }
            // A single edit must explain the first mismatch. The rest must be exact.
            fun tail(q: Int, t: Int) = start + t + n - q <= tokens.size &&
                (q until n).all { terms[it] == tokens[start + t + it - q] }
            val i = terms.indices.firstOrNull { start + it >= tokens.size || terms[it] != tokens[start + it] }
            if (i == null) {
                accept(n, EXACT)
                continue
            }
            if (n == 1) continue
            if (start + i < tokens.size && oneEdit(terms[i], tokens[start + i]) && tail(i + 1, i + 1)) {
                accept(n, TYPO)
            }
            if (n >= 3 && i > 0 && tail(i, i + 1)) accept(n + 1, MISSING)
            if (n >= 4 && tail(i + 1, i)) accept(n - 1, EXTRA)
            if (n == 2 && terms.all { it.length >= 4 } && start + 1 < tokens.size &&
                terms.indices.all {
                    tokens[start + it].startsWith(terms[it].take(3)) && oneEdit(terms[it], tokens[start + it])
                }) accept(2, 1)
        }
        val span = best ?: return null
        val first = lineOf[span.start]
        val line = text.subList(first, lineOf[span.end] + 1).joinToString(" ")
        val base = lineOf.indexOf(first)
        return Match(excerpt(line, span.start - base, span.end - base), span.score, occurrences)
    }

    private fun excerpt(line: String, first: Int, last: Int): String {
        if (line.length <= 100) return line
        val tokens = displayWord.findAll(line).toList()
        val left = tokens.getOrNull(first)?.range?.first ?: 0
        val right = tokens.getOrNull(last)?.range?.last ?: left
        val width = maxOf(98, right - left + 1)
        var start = ((left + right + 1 - width) / 2).coerceIn(0, line.length - width)
        var end = start + width
        while (start > 0 && start < left && !line[start - 1].isWhitespace()) start++
        while (end < line.length && end > start && !line[end].isWhitespace() && end > right + 1) end--
        return (if (start > 0) "…" else "") + line.substring(start, end).trim() +
            (if (end < line.length) "…" else "")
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
