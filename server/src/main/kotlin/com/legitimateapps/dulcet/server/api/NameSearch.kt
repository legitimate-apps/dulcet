package com.legitimateapps.dulcet.server.api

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
    return if ('-' in raw || '/' in raw) key + " " + key.replace(" ", "") else key
}

/**
 * The names people search by, stored beside the catalog so that every connection reads the same
 * ones. They follow the journal inside the transaction that changes the catalog, and catch up from
 * it when a server without them wrote in between. Everything here can be made again.
 */
internal class NameSearch(db: Db) {
    init {
        db.write {
            for (table in fields.keys) execute("CREATE TABLE IF NOT EXISTS names_$table (id TEXT PRIMARY KEY, words TEXT NOT NULL) WITHOUT ROWID")
            follow(this)
        }
        db.beforeCommit(::follow)
    }

    private fun follow(session: Db.Session) = with(session) {
        val head = long("SELECT seq FROM sqlite_sequence WHERE name='api_journal'")
        val seen = string("SELECT value FROM meta WHERE key='$POSITION'")?.toLongOrNull()
        if (seen == head) return@with
        val floor = string("SELECT value FROM meta WHERE key='api_journal_floor'")?.toLongOrNull() ?: 0L
        val changed = if (seen == null || seen > head || seen < floor) null else
            query("SELECT DISTINCT type,id FROM api_journal NOT INDEXED WHERE seq>? AND type IN ('artist','album','track')", seen) { it.string("type") to it.string("id") }
                // An import is quicker all at once.
                .takeIf { it.size <= ONE_BY_ONE }
        for ((table, columns) in fields) {
            fun words(row: Db.Row) = columns.joinToString(" ") { nameKey(row.string(it)) }
            val select = "SELECT id,${columns.joinToString()} FROM $table"
            if (changed == null) {
                execute("DELETE FROM names_$table")
                batch("INSERT INTO names_$table VALUES (?,?)", query("$select ORDER BY id") { listOf(it.string("id"), words(it)) })
            } else for ((_, id) in changed.filter { it.first == table }) {
                val words = single("$select WHERE id=?", id, map = ::words)
                if (words == null) execute("DELETE FROM names_$table WHERE id=?", id)
                else execute("INSERT INTO names_$table VALUES (?,?) ON CONFLICT(id) DO UPDATE SET words=excluded.words WHERE words<>excluded.words", id, words)
            }
        }
        execute("INSERT INTO meta(key,value) VALUES('$POSITION',?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", head.toString())
    }

    private companion object {
        /** The journal row the names are up to date with. Change the key when the way names are folded changes. */
        const val POSITION = "name_search_v1"
        const val ONE_BY_ONE = 2_000
    }
}

internal fun nameWords(raw: String) = nameSearchKey(raw).split(' ').filter(String::isNotEmpty)

internal fun nameClause(table: String, alias: String, words: List<String>): Pair<String, List<Any?>> {
    if (words.isEmpty()) return "1=1" to emptyList()
    val matches = words.joinToString(" AND ") { "instr(words, ?) > 0" }
    return "$alias.id IN (SELECT id FROM names_$table WHERE $matches)" to words
}
