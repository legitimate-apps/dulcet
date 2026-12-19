package com.legitimateapps.dulcet.server.discover

import com.legitimateapps.dulcet.server.HomeStorefront
import com.legitimateapps.dulcet.server.db.Db
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth

/**
 * When a recently dated album first came out in any edition, which its tags do not say: MusicBrainz's
 * first release date for the album's release group. Looked up in the background, one album at a time
 * through the shared polite queue, and kept for good once known. Only the MusicBrainz release id goes
 * upstream.
 */
class FirstReleases(
    private val db: Db,
    private val client: MusicBrainzClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) : AutoCloseable {
    private val wake = Channel<Unit>(Channel.CONFLATED)
    /** Test hook: called after each round of lookups, whatever its outcome. */
    @Volatile var afterRefresh: (() -> Unit)? = null

    init {
        scope.launch {
            for (signal in wake) {
                try { pending().forEach { lookup(it) } }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { }
                finally { afterRefresh?.invoke() }
            }
        }
    }

    /** Asks about albums in the New Releases window, or dated ahead of it, that have no date yet; called after a scan commits and when the server starts. Returns at once. */
    fun refresh() { if (client.enabled) wake.trySend(Unit) }

    private fun pending(): List<String> = db.read {
        query(
            """SELECT DISTINCT lower(al.mbz_album_id) AS mbid FROM album al JOIN track t ON t.album_id=al.id
                WHERE t.release_date>=? AND al.mbz_album_id<>'' AND lower(al.mbz_album_id) NOT IN (SELECT mbz_album_id FROM album_first_release)""",
            LocalDate.now().minusDays(HomeStorefront.NEW_RELEASE_DAYS).toString(),
        ) { it.string("mbid") }
    }.mapNotNull(::mbidOrNull)

    private suspend fun lookup(releaseMbid: String) {
        repeat(ATTEMPTS) {
            try {
                val date = client.firstReleaseDate(releaseMbid).value?.takeIf { lastDay(it) != null } ?: return
                db.write { execute("INSERT OR REPLACE INTO album_first_release(mbz_album_id,released) VALUES(?,?)", releaseMbid, date) }
                return
            } catch (e: CancellationException) { throw e }
            catch (e: UpstreamUnavailable) { delay(e.retryAfterMillis?.takeIf { it <= LONGEST_WAIT } ?: return) }
            catch (_: Exception) { return }
        }
    }

    override fun close() { wake.close(); scope.cancel() }

    companion object {
        private const val ATTEMPTS = 3
        private const val LONGEST_WAIT = 600_000L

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
