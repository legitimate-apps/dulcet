package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The server's albums by name, kept from the first to the last beside the piece their page holds.
 *
 * A page's own list is one connected piece, and a letter far down puts another in its place. Without
 * the server that page would begin at the letter. This copy is read from the top while the page is open
 * and nobody scrolls, one request at a time, and never on a metered or constrained network. Its page
 * takes it over only without the server (§16.14).
 *
 * It is read again only when the server's albums are others than the ones it was read of, whatever the
 * scans since: [CachedListState.windowEpoch] holds what the server said of them then, not a scan.
 */
internal class WholeAlbumList(private val reader: LibraryReader) {
    private var job: Job? = null
    private var owner: ReaderHandle? = null

    private var lostEdition: String? = null

    private fun total() = reader.serverTotals?.albums ?: reader.cache.listState(spec.listKey)?.total

    /** What the server says of its albums now: a figure over the list, or else how many there are. */
    private fun edition(): String? {
        val count = total() ?: return null
        if (!reader.cache.fitsAlbumCopy(count)) return null
        return reader.serverTotals?.albumSet ?: "count:$count"
    }

    /** Somebody looks at, or scrolls, the page of [window]: the copy goes on once that stands still. */
    fun pageMoved(window: ReaderHandle) {
        if (!reader.config.keepsWholeAlbumList) return
        owner = window
        stop()
        val edition = edition() ?: return
        if (!mayRead() || lostEdition == edition || isWhole(edition)) return
        job = reader.scope.launch {
            delay(reader.config.wholeAlbumListSettleMillis)
            readOn()
        }
    }

    /** Reading ahead is allowed again: the page that is still open goes on. */
    fun goOn() {
        owner?.let(::pageMoved)
    }

    fun pageClosed(window: ReaderHandle) {
        if (owner !== window) return
        owner = null
        stop()
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    /**
     * Without the server: gives the page's list the rows of the copy where that holds more, and says
     * whether it did. They are of no scan, so the first read with the server back replaces them.
     */
    fun restorePage(): Boolean {
        val copy = reader.cache.listState(LIST_KEY)?.takeIf { it.endLoadedOffset > 0 } ?: return false
        val own = reader.cache.listState(spec.listKey)
        if (own != null) {
            val hasStart = own.firstLoadedOffset == 0 && own.endLoadedOffset > 0
            // A copy still being read must not take away rows further down that somebody looks at.
            if (copy.endLoadedOffset < own.endLoadedOffset || (hasStart && copy.endLoadedOffset == own.endLoadedOffset)) return false
        }
        reader.cache.copyList(LIST_KEY, copy.copy(listKey = spec.listKey, windowEpoch = null, lastAccessWall = reader.cache.now()))
        return true
    }

    private fun mayRead() = reader.online && !reader.networkConstrained && !reader.inBackground

    private fun isWhole(edition: String): Boolean =
        reader.cache.listState(LIST_KEY)?.let { it.coverage == CacheCoverage.Complete && it.windowEpoch == edition && it.endLoadedOffset == total() } == true

    /** Reads on from where the copy ends. Whatever fails is read when the page next stands still. */
    private suspend fun readOn() {
        val size = reader.config.wholeAlbumListPageSize
        val edition = edition() ?: return
        val count = total() ?: return
        if (isWhole(edition)) return
        val held = reader.cache.listState(LIST_KEY)
        var offset = if (held?.windowEpoch == edition) held.endLoadedOffset else 0
        while (mayRead() && offset < count) {
            val sent = try {
                reader.sendChecked(spec.endpoint, spec.parameters + (spec.sizeParameter!! to "$size") + (spec.offsetParameter to "$offset"))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                return
            }
            val page = try {
                spec.parse(sent.response.body)
            } catch (_: LibraryRequestFailure) {
                return
            }
            // The albums changed under this page: its places may be others by now.
            if (edition() != edition || total() != count) return
            if (offset > 0 && reader.cache.listState(LIST_KEY)?.endLoadedOffset != offset) {
                lostEdition = edition
                return
            }
            val now = reader.cache.now()
            val end = offset + page.members.size
            if (end <= offset || end > count || (sent.response.totalCount != null && sent.response.totalCount != count)) return
            val ends = end == count
            reader.cache.writeWindowPage(
                CacheWriteStamp(sent.issueSeq, now, reader.sessionEpoch?.key),
                CacheEntitySource.ListPage,
                CachedListState(
                    LIST_KEY, edition, null, 0, end, count,
                    if (ends) CacheCoverage.Complete else CacheCoverage.Open, now, now, sent.issueSeq,
                ),
                pageStart = offset,
                replacedEnd = offset + size,
                members = page.members,
                entities = page.entities,
            )
            reader.cache.evictIfNeeded()
            if (reader.cache.listState(LIST_KEY)?.endLoadedOffset != end) {
                lostEdition = edition
                return
            }
            offset = end
        }
    }

    companion object {
        val QUERY = LibraryQuery.AlbumList(AlbumListType.AlphabeticalByName)
        private val spec = ListRequestSpec.of(QUERY)
        private val LIST_KEY = "${spec.listKey}#whole"
    }
}
