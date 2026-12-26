package com.legitimateapps.dulcet.server.api

import com.legitimateapps.dulcet.server.ServerContext
import com.legitimateapps.dulcet.server.db.Db
import com.legitimateapps.dulcet.server.fold

private fun caseFold(value: String) = fold(value).replace("ß", "ss").replace('ς', 'σ')

// Keep identity, ordering and exact credit comparisons on their original fold.
private fun nameSearchKey(value: String): String {
    val folded = caseFold(value.replace("´", ""))
    val key = buildString(folded.length) {
        fun space() {
            if (isNotEmpty() && last() != ' ') append(' ')
        }
        folded.forEachIndexed { index, c ->
            when {
                c in "'’‘‛ʼʻ`′." -> Unit
                c.isLetterOrDigit() -> append(c)
                c == '&' -> {
                    space()
                    append("and ")
                }
                c == '$' && (folded.getOrNull(index - 1)?.isLetter() == true ||
                    folded.getOrNull(index + 1)?.isLetter() == true) -> append('s')
                c == '!' && folded.getOrNull(index - 1)?.isLetter() == true &&
                    folded.getOrNull(index + 1)?.isLetter() == true -> append('i')
                else -> space()
            }
        }
    }.trimEnd()
    return key.ifEmpty { caseFold(value) }
}

/** Fold fields separately so punctuation-only names survive alongside ordinary credits. */
private val fields = mapOf(
    "artist" to listOf("name"),
    "album" to listOf("name", "album_artist"),
    "track" to listOf("title", "album", "artist", "album_artist"),
)

/** One field as it is searched, with what a hyphen or slash separates also written together. */
private fun nameKey(raw: String): String {
    val key = nameSearchKey(raw)
    // Join inside a name only, never across a title/credit boundary.
    return if (('-' in raw || '/' in raw) && ' ' in key) key + NameSearch.JOINED + key.replace(" ", "") else key
}

/**
 * The names people search by, stored beside the catalog so that every connection reads the same
 * ones. They follow the journal inside the transaction that changes the catalog, and catch up from
 * it when a server without them wrote in between. Everything here can be made again.
 */
internal class NameSearch(db: Db) {
    /** The words of these names, for typing mistakes. */
    val words = KnownWords()

    private var publish: (() -> Unit)? = null

    init {
        db.write {
            for (table in fields.keys) execute("CREATE TABLE IF NOT EXISTS names_$table (id TEXT PRIMARY KEY, words TEXT NOT NULL) WITHOUT ROWID")
            if (!follow(this, starting = true)) {
                for (table in fields.keys) query("SELECT id,words FROM names_$table ORDER BY id") { words.add(table, it.string("id"), it.string("words")) }
            }
        }
        db.beforeCommit { follow(it, starting = false) }
        db.afterCommit { publish?.invoke(); publish = null }
    }

    /** Returns true when a full rebuild supplied the words as well as the stored names. */
    private fun follow(session: Db.Session, starting: Boolean): Boolean = with(session) {
        publish = null
        val head = long("SELECT seq FROM sqlite_sequence WHERE name='api_journal'")
        val seen = string("SELECT value FROM meta WHERE key='$POSITION'")?.toLongOrNull()
        if (seen == head) return@with false
        val floor = string("SELECT value FROM meta WHERE key='api_journal_floor'")?.toLongOrNull() ?: 0L
        val changed = if (seen == null || seen > head || seen < floor) null else
            query("SELECT DISTINCT type,id FROM api_journal NOT INDEXED WHERE seq>? AND type IN ('artist','album','track')", seen) { it.string("type") to it.string("id") }
                // An import is quicker all at once.
                .takeIf { it.size <= ONE_BY_ONE }
        val rebuilt = if (changed == null) KnownWords() else null
        val edits = ArrayList<KnownWords.Change>()
        for ((table, columns) in fields) {
            fun names(row: Db.Row) = columns.joinToString(FIELD.toString()) { nameKey(row.string(it)) }
            val select = "SELECT id,${columns.joinToString()} FROM $table"
            if (changed == null) {
                execute("DELETE FROM names_$table")
                val rows = query("$select ORDER BY id") { listOf(it.string("id"), names(it)) }
                batch("INSERT INTO names_$table VALUES (?,?)", rows)
                rows.forEach { (id, names) -> rebuilt!!.add(table, id, names) }
            } else for ((_, id) in changed.filter { it.first == table }) {
                val names = single("$select WHERE id=?", id, map = ::names)
                val before = string("SELECT words FROM names_$table WHERE id=?", id)
                if (before == names) continue
                if (!starting) edits.add(KnownWords.Change(table, id, before, names))
                if (names == null) execute("DELETE FROM names_$table WHERE id=?", id)
                else execute("INSERT INTO names_$table VALUES (?,?) ON CONFLICT(id) DO UPDATE SET words=excluded.words", id, names)
            }
        }
        execute("INSERT INTO meta(key,value) VALUES('$POSITION',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", head.toString())
        if (rebuilt != null) {
            if (starting) words.replace(rebuilt) else publish = { words.replace(rebuilt) }
        } else if (edits.isNotEmpty()) publish = { words.update(edits) }
        rebuilt != null
    }

    companion object {
        /** Between the fields of a row, its own name first, and before a name's joined spelling. No searched word holds them. */
        const val FIELD = '\n'
        const val JOINED = '\t'

        /** The journal row the names are up to date with. Change the key when the way names are folded changes. */
        private const val POSITION = "name_search_v2"
        private const val ONE_BY_ONE = 2_000
    }
}

internal fun nameWords(raw: String) = nameSearchKey(raw).split(' ').filter(String::isNotEmpty)

/** What a search found, best first and whole; the caller takes its page. */
internal class NameSearchResult(val artists: List<String>, val albums: List<String>, val songs: List<String>)

/**
 * Finds and ranks names for one listener, before anything is cut to a page: an artist's best-known
 * songs are then on the first one wherever they stand in the alphabet (spec §18.1). Reads the
 * database and memory only, so it is safe inside a request's snapshot.
 */
internal class NameFinder(private val ctx: ServerContext, private val userId: String, private val words: List<String>) {
    private class Hit(val id: String, val names: String, val rank: Int)
    private class Standing(val listeners: Long, val plays: Int, val year: Int, val album: String, val albumId: String, val disc: Int, val track: Int)

    private val rank = NameRank(words)
    private val found = HashMap<String, List<Hit>>()

    private fun literal(table: String) = found.getOrPut(table) {
        // One letter stands somewhere in nearly every name: the names that begin with it are the ones meant.
        words.singleOrNull()?.takeIf { it.length == 1 }?.let { letter ->
            read(table, "substr(n.words,1,1)=?", listOf(letter), literal = true).takeIf { it.size >= SearchTypos.ENOUGH_ROWS }?.let { return@getOrPut it }
        }
        read(table, words.joinToString(" AND ") { "instr(n.words, ?) > 0" }, words, literal = true)
    }

    /** Nothing here holds what was typed, not even with a typing mistake. */
    fun findsNothing(): Boolean = TABLES.all { literal(it).isEmpty() } && TABLES.all { mistyped(it).isEmpty() }

    /**
     * The words of the artist a search begins or ends with, the longest such name: "kid cudi day n nite"
     * without the song is still Kid Cudi. Null when it holds nobody's whole name.
     */
    fun artistIn(): List<String>? {
        if (words.size < 2) return null
        return read("artist", "1=1", emptyList(), literal = true).mapNotNull { hit ->
            val name = hit.names.substringBefore(NameSearch.FIELD).substringBefore(NameSearch.JOINED).split(' ').filter(String::isNotEmpty)
            listOf(name, name.drop(1).takeIf { name.firstOrNull() == "the" }.orEmpty())
                .firstOrNull { it.isNotEmpty() && it.size < words.size && (words.take(it.size) == it || words.takeLast(it.size) == it) }
        }.maxByOrNull { it.sumOf(String::length) }
    }

    private fun read(table: String, where: String, args: List<String>, literal: Boolean): List<Hit> = ctx.db.read {
        val seen = ctx.access.catalogPredicate(userId, table, "x")
        val hasAlbums = if (table != "artist") null else if (seen == "1=1") "x.album_count > 0" else
            "EXISTS(SELECT 1 FROM album_artist aa JOIN track vt ON vt.album_id=aa.album_id WHERE aa.artist_id=x.id AND ${ctx.access.catalogPredicate(userId, "track", "vt")})"
        val shown = listOfNotNull(hasAlbums, seen.takeIf { it != "1=1" })
        val join = if (shown.isEmpty()) "" else "JOIN $table x ON x.id=n.id AND ${shown.joinToString(" AND ")}"
        query("SELECT n.id,n.words FROM names_$table n $join WHERE $where", *args.toTypedArray()) { row ->
            val names = row.string("words")
            rank.of(names, literal)?.let { Hit(row.string("id"), names, it) }
        }.filterNotNull()
    }

    /**
     * Ids of [table], best first, enough of them for the first [wanted]. When the search finds hardly
     * anything in all, names a typing mistake away follow what was typed right.
     */
    fun ids(table: String, wanted: Int): List<String> {
        var hits = literal(table)
        if (hits.size < SearchTypos.ENOUGH_ROWS && TABLES.sumOf { literal(it).size } < SearchTypos.ENOUGH_ROWS) hits = hits + mistyped(table)
        val byRank = hits.groupBy { it.rank }
        val ids = ArrayList<String>()
        for (rank in byRank.keys.sorted()) {
            if (ids.size >= wanted) break
            val tied = byRank.getValue(rank)
            val known = if (table == "track") standings(tied) else emptyMap()
            val listeners = when (table) {
                "artist" -> artistListeners(ctx, userId, tied.map(Hit::id))
                "album" -> albumListeners(ctx, userId, tied.map(Hit::id))
                else -> emptyMap()
            }
            val carried = NameRank.isCarried(rank)
            val byStanding = compareByDescending<Standing?> { it?.listeners ?: 0 }.thenByDescending { it?.plays ?: 0 }
                .thenByDescending { it?.year ?: 0 }.thenBy { it?.album.orEmpty() }.thenBy { it?.albumId.orEmpty() }
                .thenBy { it?.disc ?: 1 }.thenBy { it?.track ?: Int.MAX_VALUE }
            class Row(val id: String, val name: String, val standing: Standing?)
            tied.map { Row(it.id, it.names.substring(0, it.names.indexOfFirst { c -> c == NameSearch.FIELD || c == NameSearch.JOINED }.let { end -> if (end < 0) it.names.length else end }), known[it.id]) }
                .sortedWith { a, b ->
                    var order = if (carried && (a.standing != null || b.standing != null)) byStanding.compare(a.standing, b.standing) else 0
                    if (order == 0) order = (b.standing?.listeners ?: listeners[b.id] ?: 0).compareTo(a.standing?.listeners ?: listeners[a.id] ?: 0)
                    if (order == 0) order = (b.standing?.plays ?: 0).compareTo(a.standing?.plays ?: 0)
                    if (order == 0) order = a.name.compareTo(b.name)
                    if (order == 0) order = a.id.compareTo(b.id)
                    order
                }.mapTo(ids, Row::id)
        }
        return ids
    }

    private fun mistyped(table: String): List<Hit> {
        val already = literal(table).mapTo(HashSet(), Hit::id)
        return ctx.knownWords.near(table, words, NEAREST_ROWS).filter { it !in already }.chunked(500)
            .flatMap { ids -> read(table, "n.id IN (${ids.joinToString(",") { "?" }})", ids, literal = false) }
    }

    /** What orders songs that match alike: how well known they are, own plays, then album order. */
    private fun standings(songs: List<Hit>): Map<String, Standing> = songs.map(Hit::id).chunked(500).flatMap { ids ->
        ctx.db.read {
            query(
                """SELECT t.id,t.album,t.album_id,t.disc_no,t.track_no,COALESCE(t.year,al.year) AS made,
                          COALESCE(a.play_count,0) AS plays,COALESCE(p.listeners,0) AS listeners
                   FROM track t LEFT JOIN album al ON al.id=t.album_id LEFT JOIN track_popularity p ON p.track_id=t.id
                   LEFT JOIN annotation a ON a.user_id=? AND a.item_type='song' AND a.item_id=t.id
                   WHERE t.id IN (${ids.joinToString(",") { "?" }})""",
                userId, *ids.toTypedArray(),
            ) {
                it.string("id") to Standing(
                    it.long("listeners"), it.int("plays"), it.intOrNull("made") ?: 0, it.string("album").lowercase(), it.string("album_id"),
                    it.intOrNull("disc_no") ?: 1, it.intOrNull("track_no") ?: Int.MAX_VALUE,
                )
            }
        }
    }.toMap()

    private companion object {
        val TABLES = listOf("artist", "album", "track")
        const val NEAREST_ROWS = 2_000
    }
}
