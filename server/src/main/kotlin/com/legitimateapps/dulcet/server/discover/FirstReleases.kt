package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.HomeStorefront
import com.legitimateapps.dulcet.server.db.Db
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.LocalDate
import java.time.YearMonth

/**
 * When an album first came out in any edition, which its tags do not say: MusicBrainz's first release
 * date for the album's release group, and whether that is a compilation. Looked up in the background
 * through the shared polite queue, albums in the New Releases window first and one at a time, the rest
 * of the library in batches, and kept for good once known. Only MusicBrainz release ids go upstream.
 */
class FirstReleases(
    private val db: Db,
    private val client: MusicBrainzClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
    private val identity: AlbumIdentity? = null,
) : AutoCloseable {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** Test hook: called after each round of lookups, whatever its outcome. */
    @Volatile var afterRefresh: (() -> Unit)? = null

    init {
        db.write { execute("CREATE TABLE IF NOT EXISTS discover_open_released(target TEXT PRIMARY KEY,released TEXT NOT NULL) WITHOUT ROWID") }
        scope.launch {
            for (signal in wake) {
                try { pending().forEach { lookup(it) }; library() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
                finally { afterRefresh?.invoke() }
            }
        }
    }

    /** Asks about albums that have no date yet; called after a scan commits and when the server starts. Returns at once. */
    fun refresh() { if (client.enabled) wake.trySend(Unit) }

    private fun pending(): List<String> = db.read {
        query(
            """SELECT DISTINCT lower(al.mbz_album_id) AS mbid FROM album al JOIN track t ON t.album_id=al.id
                WHERE t.release_date>=? AND al.mbz_album_id<>'' AND lower(al.mbz_album_id) NOT IN (SELECT mbz_album_id FROM album_first_release)""",
            LocalDate.now().minusDays(HomeStorefront.NEW_RELEASE_DAYS).toString(),
        ) { it.string("mbid") }
    }.mapNotNull(::mbidOrNull)

    /** Every album not asked about this way yet. One MusicBrainz does not know is asked about again after the next scan. */
    private suspend fun library() {
        val open = db.read {
            query(
                """SELECT DISTINCT lower(al.mbz_album_id) AS mbid FROM album al WHERE al.mbz_album_id<>''
                    AND lower(al.mbz_album_id) NOT IN (SELECT mbz_album_id FROM album_first_release WHERE compilation IS NOT NULL) ORDER BY 1""",
            ) { it.string("mbid") }
        }.mapNotNull(::mbidOrNull)
        for (batch in open.chunked(MusicBrainzClient.BATCH)) {
            val found = patiently(BATCH_ATTEMPTS) { client.firstReleases(batch) } ?: return
            val rows = found.mapNotNull { (id, first) -> first.date?.takeIf { lastDay(it) != null }?.let { listOf(id, it, if (first.compilation) 1 else 0) } }
            db.write { batch("INSERT OR REPLACE INTO album_first_release(mbz_album_id,released,compilation) VALUES(?,?,?)", rows) }
        }
    }

    /** [ask]'s answer, waiting as long as MusicBrainz says to when it is busy; null when it stays out of reach. */
    private suspend fun <T> patiently(attempts: Int, ask: suspend () -> T): T? {
        repeat(attempts) {
            try { return ask() }
            catch (e: CancellationException) { throw e }
            catch (e: UpstreamUnavailable) { delay(e.retryAfterMillis?.takeIf { it <= LONGEST_WAIT } ?: return null) }
            catch (_: Exception) { return null }
        }
        return null
    }

    private suspend fun lookup(releaseMbid: String) {
        val date = patiently(ATTEMPTS) { client.firstReleaseDate(releaseMbid).value }?.takeIf { lastDay(it) != null } ?: return
        db.write { execute("INSERT OR REPLACE INTO album_first_release(mbz_album_id,released) VALUES(?,?)", releaseMbid, date) }
    }

    /**
     * Deezer dates an album by the edition it sells, so one put up again in 2023 says 2023. In a list, the albums of its
     * catalogue have their first date where it is known, and none otherwise.
     */
    fun ofOpen(items: List<DiscoverItem>): List<DiscoverItem> = items.map { item ->
        if (DEEZER_ALBUM !in item.externalIds) item else known(item)?.let(item::firstOut) ?: item.undated()
    }

    /** From the library's own copy, or from MusicBrainz since somebody opened the page. */
    private fun known(item: DiscoverItem): String? {
        val target = item.externalIds[DEEZER_ALBUM] ?: return null
        return db.read {
            val copies = item.availability.libraryItems.filter { it.type == "album" }.mapNotNull {
                string("SELECT f.released FROM album al JOIN album_first_release f ON f.mbz_album_id=lower(al.mbz_album_id) WHERE al.id=? AND al.mbz_album_id<>''", it.id)
            }
            copies.minOrNull() ?: string("SELECT released FROM discover_open_released WHERE target=?", target)
        }
    }

    /**
     * [item] with its first date, looked up once where none is kept. A page waits a second for it. When that isn't enough, or
     * MusicBrainz can't be reached, the page has no date rather than the wrong one, and a later answer serves the next visit.
     */
    suspend fun find(item: DiscoverItem): DiscoverItem {
        val target = item.externalIds[DEEZER_ALBUM] ?: return item
        known(item)?.let { return item.firstOut(it) }
        val undated = item.undated()
        if (identity == null || !client.enabled) return undated
        val answer = scope.async {
            try {
                // Deezer's own date stands only for an album MusicBrainz doesn't have.
                val album = identity.find(target, item.title, item.artist) ?: return@async item
                val date = (album.releaseDate ?: album.externalIds[DiscoverKind.Album.registryKey]?.let { client.album(it).value.releaseDate })
                    ?.takeIf { lastDay(it) != null } ?: return@async item
                db.write { execute("INSERT OR REPLACE INTO discover_open_released(target,released) VALUES(?,?)", target, date) }
                item.firstOut(date)
            } catch (e: CancellationException) { throw e } catch (_: Exception) { undated }
        }
        return withTimeoutOrNull(PAGE_WAIT) { answer.await() } ?: undated
    }

    override fun close() { wake.close(); scope.cancel() }

    companion object {
        private const val ATTEMPTS = 3
        /** MusicBrainz often answers "busy, try again in a second" several times running. */
        private const val BATCH_ATTEMPTS = 60
        private const val LONGEST_WAIT = 600_000L
        private const val PAGE_WAIT = 1_000L

        /** The last day a full or partial date ("1999", "1999-04") can mean, or null when it is not a date. */
        fun lastDay(date: String): LocalDate? = runCatching {
            when (date.length) {
                4 -> LocalDate.of(date.toInt(), 12, 31)
                7 -> YearMonth.parse(date).atEndOfMonth()
                else -> LocalDate.parse(date)
            }
        }.getOrNull()
    }
}

private fun DiscoverItem.undated() = copy(releaseDate = null, year = null)
private fun DiscoverItem.firstOut(date: String) = copy(releaseDate = date, year = date.take(4).toIntOrNull())
