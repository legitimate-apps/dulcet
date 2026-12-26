package com.legitimateapps.dulcet.core

import app.cash.sqldelight.db.SqlDriver
import com.legitimateapps.dulcet.database.DulcetDatabase
import com.legitimateapps.dulcet.database.SelectQueueState
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

internal data class ServerId(val value: String) {
    init {
        require(value.isNotBlank())
    }
}

internal enum class QueueSourceKind(internal val storageValue: String) {
    Library("library"),
    Album("album"),
    Playlist("playlist"),
    Search("search"),
    Artist("artist"),
}

internal data class QueueSourceContext(
    val kind: QueueSourceKind,
    val sourceId: ProviderItemId?,
    val displayName: String,
) {
    init {
        require(displayName.isNotBlank())
        if (kind == QueueSourceKind.Search || kind == QueueSourceKind.Library) {
            require(sourceId == null)
        } else {
            requireNotNull(sourceId)
        }
    }
}

internal enum class QueueAddedBy(internal val storageValue: String) {
    PlayNow("play_now"),
    PlayNext("play_next"),
    AddToQueue("add_to_queue"),
    Autoplay("autoplay"),
}

internal data class QueueEntry(
    val queueEntryId: QueueEntryId,
    val providerItemId: ProviderItemId,
    val sourceContext: QueueSourceContext,
    val addedBy: QueueAddedBy,
    /** Policy metadata belongs to this durable queue entry, including after process recreation. */
    val duration: Duration? = null,
    val albumRawId: String? = null,
) {
    init {
        val sourceId = sourceContext.sourceId
        require(sourceId == null || sourceId.providerInstanceId == providerItemId.providerInstanceId)
    }
}

internal enum class QueueRepeatMode(internal val storageValue: String) {
    Off("off"),
    All("all"),
    One("one"),
}

internal enum class QueueShuffleState { Disabled, Enabled }

internal enum class QueueInsertionMode { PlayNext, Append }

/** Where a station's songs come from: `dulcetRadio` on a server that offers it, or plain requests. */
internal enum class StationSource(internal val storageValue: String) {
    /** [QueueStation.id] is the server's own opaque station id. */
    Server("server"),
    /** [QueueStation.id] is a genre's name. */
    Genre("genre"),
    /** [QueueStation.id] is the decade's first year. */
    Decade("decade"),
    /** [QueueStation.id] is an artist's id. */
    Artist("artist"),
}

/**
 * The station a queue plays (spec §29.4): the queue is the part of it that has arrived, and
 * [nextOffset] is where the rest continues in the order [session] names. It is stored with the
 * queue, so a relaunch carries on where the last page ended.
 */
internal data class QueueStation(
    val source: StationSource,
    val id: String,
    val title: String,
    val session: String,
    val nextOffset: Int,
) {
    init {
        require(id.isNotBlank() && title.isNotBlank() && session.isNotBlank())
        require(nextOffset >= 0)
    }
}

/** Copy numbers belong to the source order, even when playback starts shuffled. */
internal fun List<QueueEntry>.playlistCopies(): Map<QueueEntryId, Int> {
    if (none { it.sourceContext.kind == QueueSourceKind.Playlist }) return emptyMap()
    val counts = mutableMapOf<Pair<ProviderItemId?, ProviderItemId>, Int>()
    return buildMap {
        for (entry in this@playlistCopies) {
            if (entry.sourceContext.kind != QueueSourceKind.Playlist || entry.addedBy != QueueAddedBy.PlayNow) continue
            val key = entry.sourceContext.sourceId to entry.providerItemId
            val copy = counts[key] ?: 0
            if (copy > 0) put(entry.queueEntryId, copy)
            counts[key] = copy + 1
        }
    }
}

internal data class QueueOrder(
    val serverId: ServerId,
    val entries: List<QueueEntry>,
    val playlistCopies: Map<QueueEntryId, Int> = emptyMap(),
) {
    val positions = entries.withIndex().associate { it.value.queueEntryId to it.index }

    init {
        require(positions.size == entries.size)
        require(entries.all { it.providerItemId.providerInstanceId == serverId.value })
    }
}

internal data class QueueState(
    val order: QueueOrder,
    val currentIndex: Int?,
    val repeatMode: QueueRepeatMode,
    val shuffleState: QueueShuffleState,
    val station: QueueStation? = null,
) {
    constructor(
        serverId: ServerId,
        entries: List<QueueEntry>,
        currentIndex: Int?,
        repeatMode: QueueRepeatMode,
        shuffleState: QueueShuffleState,
        station: QueueStation? = null,
    ) : this(QueueOrder(serverId, entries), currentIndex, repeatMode, shuffleState, station)

    val serverId get() = order.serverId
    val entries get() = order.entries

    init {
        require(currentIndex == null || currentIndex in entries.indices)
    }

    internal companion object {
        fun empty(serverId: ServerId): QueueState = QueueState(
            serverId = serverId,
            entries = emptyList(),
            currentIndex = null,
            repeatMode = QueueRepeatMode.Off,
            shuffleState = QueueShuffleState.Disabled,
        )
    }
}

private data class StoredQueueEntry(
    val entry: QueueEntry,
    val originalPosition: Long,
    val playbackPosition: Long,
)

internal interface ActiveQueuePersistence {
    fun activeServerId(): ServerId?
    fun activate(serverId: ServerId)
    fun load(serverId: ServerId): QueueState
}

/**
 * How many times, in this process, a write to the persisted queue tables has been committed or
 * attempted. Every database [DulcetDatabaseStore.open] hands out counts its own committed writes
 * here ([QueueWriteCountingDriver]), whichever composition or connection made them: account
 * removal deletes these tables through the download composition's database, not through
 * [PersistentQueueStore]. The store also counts its own writes directly, so a driver opened any
 * other way cannot hide them. A count that has not moved means the queue is as last read.
 */
@OptIn(ExperimentalAtomicApi::class)
internal object QueueTableWrites {
    internal val tables: Set<String> = setOf("queue_state", "queue_entry", "active_queue")
    private val count = AtomicLong(0)

    fun current(): Long = count.load()

    fun record() {
        count.fetchAndAdd(1)
    }
}

/**
 * Counts committed queue-table writes made through [delegate]. SQLDelight notifies a driver's
 * listeners with the tables a statement wrote, after the outermost transaction commits, or at once
 * outside a transaction; a rolled-back transaction notifies nothing and changed nothing.
 */
internal class QueueWriteCountingDriver(private val delegate: SqlDriver) : SqlDriver by delegate {
    override fun notifyListeners(vararg queryKeys: String) {
        if (queryKeys.any { it in QueueTableWrites.tables }) QueueTableWrites.record()
        delegate.notifyListeners(*queryKeys)
    }
}

internal class PersistentQueueStore(
    private val database: DulcetDatabase,
) : ActiveQueuePersistence {
    private class ActiveRead(val writes: Long, val state: QueueState?)

    @Volatile
    private var activeRead: ActiveRead? = null

    /**
     * The active account's queue, or null with no active account, read from the database only when
     * a queue write has happened since the last read ([QueueTableWrites]). Playback publishes a
     * snapshot about twice a second; a publication that changed nothing reads nothing. The count
     * is taken before the read, so a write landing during the read leaves the next call reading
     * again.
     */
    fun loadActive(): QueueState? {
        val writes = QueueTableWrites.current()
        activeRead?.takeIf { it.writes == writes }?.let { return it.state }
        return database.transactionWithResult {
            val state = activeServerId()?.let(::load)
            afterCommit { activeRead = ActiveRead(writes, state) }
            state
        }
    }

    private inline fun <T> write(block: () -> T): T = try {
        block()
    } finally {
        QueueTableWrites.record()
    }

    fun replaceQueue(state: QueueState, original: List<QueueEntry> = state.entries, activate: Boolean = false) {
        require(original.size == state.entries.size)
        val stored = original.mapIndexed { index, entry ->
            StoredQueueEntry(entry, index.toLong(), state.order.positions.getValue(entry.queueEntryId).toLong())
        }
        writeQueue(state, stored, replacesStation = true, activate = activate)
    }

    /** The repeat mode to carry into the next queue: a station plays straight through without changing it. */
    fun repeatModeToCarry(serverId: ServerId): QueueRepeatMode =
        database.queueQueries.selectRepeatBeforeStation(serverId.value).executeAsOneOrNull()
            ?.let { queueRepeatMode(it.station_repeat_before ?: it.repeat_mode) } ?: QueueRepeatMode.Off

    /**
     * Adds a station's next page at the end and moves its place, together: a process that ends
     * between the two would otherwise hear the page twice or never. Nothing already queued moves.
     */
    fun appendStationPage(serverId: ServerId, entries: List<QueueEntry>, session: String, nextOffset: Int): QueueState {
        require(entries.all { it.providerItemId.providerInstanceId == serverId.value })
        write {
            database.transaction {
                val start = selectByOriginalPosition(serverId).size.toLong()
                entries.forEachIndexed { offset, entry -> insertEntry(serverId, entry, start + offset, start + offset) }
                database.queueQueries.advanceQueueStation(session, nextOffset.toLong(), serverId.value)
            }
        }
        return load(serverId)
    }

    /**
     * Goes on with the list this queue was started from, in one write: [entries] follow the person's own
     * songs, before AutoPlay's, and of the songs already heard only the last [keptHeard] stay. Shuffled, they
     * are heard in an order of their own; turning shuffle off gives them the list's.
     */
    fun goOn(serverId: ServerId, entries: List<QueueEntry>, before: QueueEntryId?, keptHeard: Int, random: Random): QueueState {
        require(entries.all { it.providerItemId.providerInstanceId == serverId.value })
        val state = load(serverId)
        val heard = state.entries.take(((state.currentIndex ?: 0) - keptHeard).coerceAtLeast(0)).mapTo(mutableSetOf()) { it.queueEntryId }
        fun <T> List<T>.with(added: List<T>, id: (T) -> QueueEntryId): List<T> {
            val place = indexOfFirst { id(it) == before }.takeIf { it >= 0 } ?: size
            return (take(place) + added + drop(place)).filter { id(it) !in heard }
        }
        val original = selectByOriginalPosition(serverId).map(StoredQueueEntry::entry).with(entries, QueueEntry::queueEntryId)
        val shuffled = state.shuffleState == QueueShuffleState.Enabled
        val places = (if (shuffled) state.entries.with(entries.shuffled(random), QueueEntry::queueEntryId) else original)
            .withIndex().associate { it.value.queueEntryId to it.index.toLong() }
        rewriteQueue(
            serverId,
            original.mapIndexed { index, entry -> StoredQueueEntry(entry, index.toLong(), places.getValue(entry.queueEntryId)) },
            state.currentIndex?.let(state.entries::get)?.queueEntryId,
            state.repeatMode,
            state.shuffleState,
        )
        return load(serverId)
    }

    /**
     * Puts songs found late where they stand in the list this queue was started from: [entries] by their place in [order],
     * that list's songs, empty where one isn't known. Each goes behind the nearest song before it that is in the queue from
     * that list, or ahead of the nearest one after it; without either it is left out, as the queue is another one by now.
     * Shuffled, it is heard anywhere among what is still to come, before [before]. What the listener chose to play next stays next.
     */
    fun place(serverId: ServerId, entries: List<Pair<Int, QueueEntry>>, order: List<String>, before: QueueEntryId?, random: Random): QueueState {
        require(entries.all { it.second.providerItemId.providerInstanceId == serverId.value })
        val state = load(serverId)
        val shuffled = state.shuffleState == QueueShuffleState.Enabled
        val original = selectByOriginalPosition(serverId).map(StoredQueueEntry::entry).toMutableList()
        val heard = state.entries.toMutableList()
        for ((index, entry) in entries) {
            // A list can hold a song twice: the second one there is the second one here.
            fun placeOf(place: Int): Int? {
                val same = original.indices.filter {
                    original[it].providerItemId.rawId == order[place] && original[it].sourceContext == entry.sourceContext &&
                        original[it].addedBy == entry.addedBy
                }
                return same.getOrNull(order.take(place).count { it == order[place] }) ?: same.lastOrNull()
            }
            fun List<QueueEntry>.pastPlayNext(from: Int): Int = (from..lastIndex).firstOrNull { this[it].addedBy != QueueAddedBy.PlayNext } ?: size
            val at = (index - 1 downTo 0).firstNotNullOfOrNull(::placeOf)?.let { original.pastPlayNext(it + 1) }
                ?: (index + 1..order.lastIndex).firstNotNullOfOrNull(::placeOf) ?: continue
            original.add(at, entry)
            val end = heard.indexOfFirst { it.queueEntryId == before }.takeIf { it >= 0 } ?: heard.size
            heard.add(random.nextInt(heard.pastPlayNext((state.currentIndex ?: -1) + 1).coerceAtMost(end), end + 1), entry)
        }
        if (original.size == state.entries.size) return state
        val places = (if (shuffled) heard else original).withIndex().associate { it.value.queueEntryId to it.index.toLong() }
        rewriteQueue(
            serverId,
            original.mapIndexed { index, entry -> StoredQueueEntry(entry, index.toLong(), places.getValue(entry.queueEntryId)) },
            state.currentIndex?.let(state.entries::get)?.queueEntryId,
            state.repeatMode,
            state.shuffleState,
        )
        return load(serverId)
    }

    /** The queue stops being a station and keeps its entries. */
    fun endStation(serverId: ServerId): QueueState {
        val repeatMode = repeatModeToCarry(serverId)
        write {
            database.transaction {
                updateState(load(serverId).copy(repeatMode = repeatMode))
                database.queueQueries.setQueueStation(null, null, null, null, null, null, serverId.value)
            }
        }
        return load(serverId)
    }

    fun enableShuffle(serverId: ServerId, random: Random = Random.Default): QueueState {
        val state = load(serverId)
        if (state.shuffleState == QueueShuffleState.Enabled) return state
        val currentEntryId = state.currentIndex?.let(state.entries::get)?.queueEntryId
        val fixedPrefixSize = state.currentIndex?.plus(1) ?: 0
        val playbackOrder =
            state.entries.take(fixedPrefixSize) + state.entries.drop(fixedPrefixSize).shuffled(random)
        val playbackPositions = playbackOrder.mapIndexed { index, entry ->
            entry.queueEntryId to index.toLong()
        }.toMap()
        val stored = selectByOriginalPosition(serverId).map { row ->
            row.copy(playbackPosition = checkNotNull(playbackPositions[row.entry.queueEntryId]))
        }
        rewriteQueue(
            serverId,
            stored,
            currentEntryId,
            state.repeatMode,
            QueueShuffleState.Enabled,
        )
        return load(serverId)
    }

    fun disableShuffle(serverId: ServerId): QueueState {
        val state = load(serverId)
        if (state.shuffleState == QueueShuffleState.Disabled) return state
        val currentEntryId = state.currentIndex?.let(state.entries::get)?.queueEntryId
        val restored = selectByOriginalPosition(serverId).map { row ->
            row.copy(playbackPosition = row.originalPosition)
        }
        rewriteQueue(
            serverId,
            restored,
            currentEntryId,
            state.repeatMode,
            QueueShuffleState.Disabled,
        )
        return load(serverId)
    }

    fun insert(
        serverId: ServerId,
        entry: QueueEntry,
        mode: QueueInsertionMode,
    ): QueueState = insertAll(serverId, listOf(entry), mode)

    fun insertAll(
        serverId: ServerId,
        entries: List<QueueEntry>,
        mode: QueueInsertionMode,
        beforeEntryId: QueueEntryId? = null,
    ): QueueState {
        if (entries.isEmpty()) return load(serverId)
        require(entries.all { it.providerItemId.providerInstanceId == serverId.value })
        require(entries.map(QueueEntry::queueEntryId).distinct().size == entries.size)
        val state = load(serverId)
        val existing = state.entries.mapTo(mutableSetOf()) { it.queueEntryId }
        require(entries.none { it.queueEntryId in existing })
        val currentEntryId = state.currentIndex?.let(state.entries::get)?.queueEntryId
        val original = selectByOriginalPosition(serverId)
        val added = entries.map { StoredQueueEntry(it, 0, 0) }
        val originalIndex = when {
            beforeEntryId != null && state.shuffleState == QueueShuffleState.Disabled ->
                original.indexOfFirst { it.entry.queueEntryId == beforeEntryId }.takeIf { it >= 0 } ?: original.size
            state.shuffleState == QueueShuffleState.Disabled ->
                insertionIndex(state.currentIndex, original.size, mode)
            mode == QueueInsertionMode.PlayNext && currentEntryId != null ->
                original.indexOfFirst { it.entry.queueEntryId == currentEntryId }
                    .takeIf { it >= 0 }?.plus(1) ?: original.size
            else -> original.size
        }
        val insertedOriginal = original.toMutableList().apply {
            addAll(originalIndex, added)
        }.mapIndexed { index, row ->
            row.copy(originalPosition = index.toLong(), playbackPosition = index.toLong())
        }
        val rewritten = if (state.shuffleState == QueueShuffleState.Disabled) {
            insertedOriginal
        } else {
            val playback = selectByPlaybackPosition(serverId).toMutableList()
            val playbackIndex = beforeEntryId?.let { id ->
                playback.indexOfFirst { it.entry.queueEntryId == id }.takeIf { it >= 0 }
            } ?: insertionIndex(state.currentIndex, playback.size, mode)
            playback.addAll(playbackIndex, insertedOriginal.subList(originalIndex, originalIndex + added.size))
            val playbackPositions = playback.mapIndexed { index, row ->
                row.entry.queueEntryId to index.toLong()
            }.toMap()
            insertedOriginal.map { row ->
                row.copy(playbackPosition = checkNotNull(playbackPositions[row.entry.queueEntryId]))
            }
        }
        rewriteQueue(
            serverId,
            rewritten,
            currentEntryId,
            state.repeatMode,
            state.shuffleState,
        )
        return load(serverId)
    }

    fun remove(serverId: ServerId, queueEntryId: QueueEntryId): QueueState =
        removeAll(serverId, setOf(queueEntryId)) ?: load(serverId)

    fun removeAll(serverId: ServerId, queueEntryIds: Set<QueueEntryId>): QueueState? = write {
        database.transactionWithResult {
            val state = load(serverId)
            val current = state.currentIndex?.let { state.entries[it].queueEntryId }
            val removed = queueEntryIds.filterTo(mutableSetOf()) { it != current && it in state.order.positions }
            if (removed.isEmpty()) return@transactionWithResult null

            val order = state.order.copy(entries = state.entries.filterNot { it.queueEntryId in removed })
            val updated = state.copy(order = order, currentIndex = current?.let { order.positions.getValue(it) })
            val originalIds = if (state.shuffleState == QueueShuffleState.Enabled) {
                database.queueQueries.selectOriginalQueueOrder(serverId.value).executeAsList()
            } else {
                null
            }
            if (removed.size == 1) {
                deleteEntry(state, removed.single(), updated.currentIndex, originalIds)
                return@transactionWithResult updated
            }
            val original = originalIds?.mapNotNull { order.positions[QueueEntryId(it)]?.let(order.entries::get) }
                ?: order.entries
            replaceQueueEntries(updated, original.mapIndexed { index, entry ->
                StoredQueueEntry(entry, index.toLong(), order.positions.getValue(entry.queueEntryId).toLong())
            })
            updated
        }
    }

    private fun deleteEntry(state: QueueState, id: QueueEntryId, currentIndex: Int?, original: List<String>?) {
        val queries = database.queueQueries
        val server = state.serverId.value
        check(queries.deleteQueueEntry(server, id.value).value == 1L)
        // Fill the vacant position first in each unique order. Unshuffled, place closes both gaps.
        for (index in state.order.positions.getValue(id) + 1 until state.entries.size) {
            place(state, state.entries[index], index - 1)
        }
        if (original != null) {
            for (index in original.indexOf(id.value) + 1 until original.size) {
                check(queries.moveOriginalQueueEntry(index.toLong() - 1, server, original[index]).value == 1L)
            }
        }
        if (currentIndex != state.currentIndex) {
            check(queries.updateQueuePosition(currentIndex?.toLong(), server).value == 1L)
        }
    }

    private fun replaceQueueEntries(state: QueueState, stored: List<StoredQueueEntry>) {
        database.queueQueries.deleteQueueEntries(state.serverId.value)
        stored.forEach { row ->
            insertEntry(state.serverId, row.entry, row.originalPosition, row.playbackPosition)
        }
        updateState(state)
    }

    /**
     * Moves one entry to [toIndex] in the order the listener sees (§14.2). While shuffled only the
     * playback order moves: the original order is what turning shuffle off restores, and a reorder
     * made inside a shuffle is not a statement about the album's order. The current entry keeps
     * its identity, so the current index follows it rather than staying on a number.
     */
    fun move(serverId: ServerId, queueEntryId: QueueEntryId, toIndex: Int): QueueState {
        write {
            database.transaction {
                val state = load(serverId)
                val from = requireNotNull(state.order.positions[queueEntryId]) { "Unknown queue entry" }
                require(toIndex in state.entries.indices) { "Move target outside the queue" }
                if (from == toIndex) return@transaction
                val step = if (from < toIndex) 1 else -1
                val queries = database.queueQueries
                fun placeAt(index: Int, position: Int) = place(state, state.entries[index], position)
                // Both positions are unique. Park the lifted entry just past the end,
                // then fill the gap one neighbour at a time before putting it down.
                placeAt(from, state.entries.size)
                var gap = from
                while (gap != toIndex) {
                    placeAt(gap + step, gap)
                    gap += step
                }
                placeAt(from, toIndex)
                state.currentIndex?.let { current ->
                    val moved = when {
                        current == from -> toIndex
                        current in minOf(from, toIndex)..maxOf(from, toIndex) -> current - step
                        else -> return@let
                    }
                    check(queries.updateQueuePosition(moved.toLong(), serverId.value).value == 1L)
                }
            }
        }
        return loadActive()?.takeIf { it.serverId == serverId } ?: load(serverId)
    }

    fun moveAll(serverId: ServerId, queueEntryIds: Set<QueueEntryId>, beforeEntryId: QueueEntryId?) = write {
        database.transaction {
            val state = load(serverId)
            val first = state.currentIndex?.plus(1) ?: 0
            val (moved, rest) = state.entries.drop(first).partition { it.queueEntryId in queueEntryIds }
            require(moved.isNotEmpty()) { "No upcoming queue entries to move" }
            val gap = if (beforeEntryId == null) {
                rest.indexOfFirst { it.addedBy == QueueAddedBy.Autoplay }.takeIf { it >= 0 } ?: rest.size
            } else {
                rest.indexOfFirst { it.queueEntryId == beforeEntryId }.also { require(it >= 0) }
            }
            moveBlock(state, first, moved, rest, gap)
        }
    }

    /** A shared queue names the new order of the songs both listeners have. */
    fun arrangeUpcoming(serverId: ServerId, queueEntryIds: List<QueueEntryId>) = write {
        database.transaction {
            val state = load(serverId)
            val first = state.currentIndex?.plus(1) ?: 0
            val upcoming = state.entries.drop(first).associateBy(QueueEntry::queueEntryId).toMutableMap()
            val moved = queueEntryIds.mapNotNull { upcoming.remove(it) }
            moveBlock(state, first, moved, upcoming.values.toList(), gap = 0)
        }
    }

    private fun moveBlock(state: QueueState, first: Int, moved: List<QueueEntry>, rest: List<QueueEntry>, gap: Int) {
        if (moved.indices.all { state.entries[first + gap + it] == moved[it] }) return
        // Park the lifted rows beyond both unique position ranges. Close gaps to the left
        // from the front, and open gaps to the right from the back.
        moved.forEachIndexed { index, entry -> place(state, entry, state.entries.size + index) }
        for (index in 0 until gap) {
            val target = first + index
            if (state.entries[target] != rest[index]) place(state, rest[index], target)
        }
        for (index in rest.lastIndex downTo gap) {
            val target = first + moved.size + index
            if (state.entries[target] != rest[index]) place(state, rest[index], target)
        }
        moved.forEachIndexed { index, entry -> place(state, entry, first + gap + index) }
    }

    private fun place(state: QueueState, entry: QueueEntry, position: Int) {
        val queries = database.queueQueries
        val changed = if (state.shuffleState == QueueShuffleState.Enabled) {
            queries.moveShuffledQueueEntry(position.toLong(), state.serverId.value, entry.queueEntryId.value)
        } else {
            queries.moveQueueEntry(position.toLong(), state.serverId.value, entry.queueEntryId.value)
        }
        check(changed.value == 1L)
    }

    /**
     * Removes every entry after the current one in the order the listener sees. With no current
     * entry everything is upcoming. Entries already played keep their positions (§14.2).
     */
    fun removeUpcoming(serverId: ServerId): QueueState = removeUpcoming(serverId, endingStation = false)

    /**
     * [removeUpcoming] for a station's queue: the rows go, the station ends and the repeat mode from
     * before it returns, all in one transaction.
     */
    fun clearUpcomingEndingStation(serverId: ServerId): QueueState = removeUpcoming(serverId, endingStation = true)

    /** [removeUpcoming] for a station that goes on from its start in the order of [session]. What the listener queued stays, and plays first. */
    fun renewStation(serverId: ServerId, session: String): QueueState {
        write {
            database.transaction {
                removeUpcoming(serverId, endingStation = false, keepsQueued = true)
                database.queueQueries.advanceQueueStation(session, 0, serverId.value)
            }
        }
        return load(serverId)
    }

    private fun removeUpcoming(serverId: ServerId, endingStation: Boolean, keepsQueued: Boolean = false): QueueState {
        val state = load(serverId)
        val upcoming = state.currentIndex?.plus(1) ?: 0
        val keep = state.entries
            .filterIndexed { index, entry ->
                index < upcoming || keepsQueued && (entry.addedBy == QueueAddedBy.PlayNext || entry.addedBy == QueueAddedBy.AddToQueue)
            }
            .map(QueueEntry::queueEntryId)
            .toSet()
        if (keep.size == state.entries.size) return if (endingStation) endStation(serverId) else state
        val currentEntryId = state.currentIndex?.let(state.entries::get)?.queueEntryId
        val original = selectByOriginalPosition(serverId)
            .filter { it.entry.queueEntryId in keep }
            .mapIndexed { index, row -> row.copy(originalPosition = index.toLong()) }
        val playbackPositions = state.entries
            .filter { it.queueEntryId in keep }
            .mapIndexed { index, entry -> entry.queueEntryId to index.toLong() }
            .toMap()
        val rewritten = original.map { row ->
            row.copy(playbackPosition = playbackPositions.getValue(row.entry.queueEntryId))
        }
        val repeatMode = if (endingStation) repeatModeToCarry(serverId) else state.repeatMode
        rewriteQueue(serverId, rewritten, currentEntryId, repeatMode, state.shuffleState, replacesStation = endingStation, station = null)
        return load(serverId)
    }

    fun setCurrentIndex(serverId: ServerId, currentIndex: Int?): QueueState {
        val entryId = currentIndex?.let { load(serverId).entries[it].queueEntryId }
        return setCurrentEntry(serverId, entryId) ?: load(serverId)
    }

    fun setCurrentEntry(serverId: ServerId, entryId: QueueEntryId?): QueueState? {
        val writes = QueueTableWrites.current()
        val cached = activeRead?.takeIf { it.writes == writes && it.state?.serverId == serverId }?.state
        var committed = false
        val updated = write {
            database.transactionWithResult {
                val queries = database.queueQueries
                val position = entryId?.let {
                    queries.selectQueueEntryPosition(serverId.value, it.value).executeAsOneOrNull()
                        ?: return@transactionWithResult null
                }
                val current = cached?.takeIf {
                    QueueTableWrites.current() == writes &&
                        (entryId == null || it.order.positions[entryId] == position?.toInt())
                }
                val state = (current ?: load(serverId)).copy(currentIndex = position?.toInt())
                if (current == null && entryId == null) queries.insertQueueStateIfMissing(serverId.value)
                check(queries.updateQueuePosition(position, serverId.value).value == 1L)
                afterCommit { committed = true }
                state
            }
        }
        // Only our driver's commit and write's own count may have intervened. A nested
        // transaction still awaiting its outer commit must not publish its selection.
        if (cached != null && committed && QueueTableWrites.current() == writes + 2) {
            activeRead = ActiveRead(writes + 2, updated)
        }
        return updated
    }

    fun setRepeatMode(serverId: ServerId, repeatMode: QueueRepeatMode): QueueState {
        val updated = load(serverId).copy(repeatMode = repeatMode)
        write {
            database.transaction {
                database.queueQueries.insertQueueStateIfMissing(serverId.value)
                updateState(updated)
            }
        }
        return load(serverId)
    }

    override fun load(serverId: ServerId): QueueState {
        val metadata = database.queueQueries.selectQueueState(serverId.value).executeAsOneOrNull()
            ?: return QueueState.empty(serverId)
        val shuffled = metadata.shuffle_enabled != 0L
        val stored = if (!shuffled) {
            selectByOriginalPosition(serverId)
        } else {
            selectByPlaybackPosition(serverId)
        }
        val original = if (shuffled) stored.sortedBy(StoredQueueEntry::originalPosition) else stored
        check(original.indices.all { original[it].originalPosition == it.toLong() })
        check(stored.map(StoredQueueEntry::playbackPosition).sorted() == stored.indices.map(Int::toLong))
        val entries = stored.map(StoredQueueEntry::entry)
        val copies = if (shuffled) original.map(StoredQueueEntry::entry).playlistCopies() else entries.playlistCopies()
        return QueueState(
            order = QueueOrder(serverId, entries, copies),
            currentIndex = metadata.current_position?.toInt(),
            repeatMode = queueRepeatMode(metadata.repeat_mode),
            shuffleState = if (shuffled) QueueShuffleState.Enabled else QueueShuffleState.Disabled,
            station = metadata.station(),
        )
    }

    private fun SelectQueueState.station(): QueueStation? {
        val source = StationSource.entries.firstOrNull { it.storageValue == station_source } ?: return null
        return QueueStation(
            source = source,
            id = station_id ?: return null,
            title = station_title ?: return null,
            session = station_session ?: return null,
            nextOffset = station_next_offset?.toInt() ?: return null,
        )
    }

    override fun activeServerId(): ServerId? =
        database.queueQueries.selectActiveServerId().executeAsOneOrNull()?.let(::ServerId)

    override fun activate(serverId: ServerId) = write {
        database.transaction {
            database.queueQueries.insertQueueStateIfMissing(serverId.value)
            database.queueQueries.activateQueue(serverId.value)
        }
    }

    private fun updateState(state: QueueState) {
        database.queueQueries.updateQueueState(
            current_position = state.currentIndex?.toLong(),
            repeat_mode = state.repeatMode.storageValue,
            shuffle_enabled = if (state.shuffleState == QueueShuffleState.Enabled) 1 else 0,
            server_id = state.serverId.value,
        )
    }

    private fun rewriteQueue(
        serverId: ServerId,
        stored: List<StoredQueueEntry>,
        currentEntryId: QueueEntryId?,
        repeatMode: QueueRepeatMode,
        shuffleState: QueueShuffleState,
        /** True when a different queue takes this one's place, with its own [station] or none. */
        replacesStation: Boolean = false,
        station: QueueStation? = null,
    ) {
        val active = if (shuffleState == QueueShuffleState.Enabled) {
            stored.sortedBy(StoredQueueEntry::playbackPosition)
        } else {
            stored.sortedBy(StoredQueueEntry::originalPosition)
        }
        val currentIndex = currentEntryId?.let { id ->
            active.indexOfFirst { it.entry.queueEntryId == id }
                .takeIf { it >= 0 }
        }
        val state = QueueState(serverId, active.map(StoredQueueEntry::entry), currentIndex, repeatMode, shuffleState, station)
        writeQueue(state, stored.sortedBy(StoredQueueEntry::originalPosition), replacesStation, activate = false)
    }

    private fun writeQueue(state: QueueState, stored: List<StoredQueueEntry>, replacesStation: Boolean, activate: Boolean) {
        val serverId = state.serverId
        val station = state.station
        write {
            database.transaction {
                database.queueQueries.insertQueueStateIfMissing(serverId.value)
                if (replacesStation) {
                    val repeatBefore = station?.let { repeatModeToCarry(serverId).storageValue }
                    database.queueQueries.setQueueStation(
                        station?.source?.storageValue, station?.id, station?.title, station?.session,
                        station?.nextOffset?.toLong(), repeatBefore, serverId.value,
                    )
                }
                replaceQueueEntries(state, stored)
                if (activate) database.queueQueries.activateQueue(serverId.value)
            }
        }
    }

    private fun insertEntry(
        serverId: ServerId,
        entry: QueueEntry,
        originalPosition: Long,
        playbackPosition: Long,
    ) {
        database.queueQueries.insertQueueEntry(
            server_id = serverId.value,
            queue_entry_id = entry.queueEntryId.value,
            raw_id = entry.providerItemId.rawId,
            source_context_kind = entry.sourceContext.kind.storageValue,
            source_context_raw_id = entry.sourceContext.sourceId?.rawId,
            source_context_display_name = entry.sourceContext.displayName,
            added_by = entry.addedBy.storageValue,
            original_position = originalPosition,
            playback_position = playbackPosition,
            duration_milliseconds = entry.duration?.inWholeMilliseconds,
            album_raw_id = entry.albumRawId,
        )
    }

    private fun selectByOriginalPosition(serverId: ServerId): List<StoredQueueEntry> =
        database.queueQueries.selectQueueEntriesByOriginalPosition(serverId.value, mapper(serverId))
            .executeAsList()

    private fun selectByPlaybackPosition(serverId: ServerId): List<StoredQueueEntry> =
        database.queueQueries.selectQueueEntriesByPlaybackPosition(serverId.value, mapper(serverId))
            .executeAsList()

    private fun mapper(serverId: ServerId) =
        { queueEntryId: String,
            rawId: String,
            sourceKind: String,
            sourceRawId: String?,
            sourceDisplayName: String,
            addedBy: String,
            originalPosition: Long,
            playbackPosition: Long,
            durationMilliseconds: Long?,
            albumRawId: String?,
        ->
            val kind = queueSourceKind(sourceKind)
            val sourceId = sourceRawId?.let { ProviderItemId(serverId.value, it) }
            StoredQueueEntry(
                entry = QueueEntry(
                    queueEntryId = QueueEntryId(queueEntryId),
                    providerItemId = ProviderItemId(serverId.value, rawId),
                    sourceContext = QueueSourceContext(kind, sourceId, sourceDisplayName),
                    addedBy = queueAddedBy(addedBy),
                    duration = durationMilliseconds?.milliseconds,
                    albumRawId = albumRawId,
                ),
                originalPosition = originalPosition,
                playbackPosition = playbackPosition,
            )
        }
}

internal interface AccountSwitchPlaybackBoundary {
    suspend fun stopPlayback()
    suspend fun finalizeCurrentScrobbleSession()
}

internal class ActiveQueueCoordinator(
    private val queues: ActiveQueuePersistence,
    private val playback: AccountSwitchPlaybackBoundary,
) {
    suspend fun switchTo(serverId: ServerId): QueueState {
        if (queues.activeServerId() == serverId) return queues.load(serverId)
        playback.stopPlayback()
        playback.finalizeCurrentScrobbleSession()
        queues.activate(serverId)
        return queues.load(serverId)
    }
}

private fun queueSourceKind(value: String): QueueSourceKind =
    QueueSourceKind.entries.singleOrNull { it.storageValue == value }
        ?: error("Unknown queue source kind")

private fun queueAddedBy(value: String): QueueAddedBy =
    QueueAddedBy.entries.singleOrNull { it.storageValue == value }
        ?: error("Unknown queue added-by value")

private fun queueRepeatMode(value: String): QueueRepeatMode =
    QueueRepeatMode.entries.singleOrNull { it.storageValue == value }
        ?: error("Unknown queue repeat mode")

private fun insertionIndex(
    currentIndex: Int?,
    queueSize: Int,
    mode: QueueInsertionMode,
): Int = when (mode) {
    QueueInsertionMode.PlayNext -> currentIndex?.plus(1) ?: queueSize
    QueueInsertionMode.Append -> queueSize
}
