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

internal class QueueRowMissing : IllegalStateException()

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
    val original: List<QueueEntry> = entries,
) {
    val playlistCopies = original.playlistCopies()
    val positions = entries.withIndex().associate { it.value.queueEntryId to it.index }

    init {
        require(positions.size == entries.size)
        if (original !== entries) {
            require(original.size == entries.size)
            val seen = BooleanArray(entries.size)
            for (entry in original) {
                val at = requireNotNull(positions[entry.queueEntryId])
                require(!seen[at] && entries[at] == entry)
                seen[at] = true
            }
        }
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
    // The owner holds the latest order, which may be ahead of storage. Only immutable values
    // cross to its writer, which also orders the next owner's first read after the last write.
    private class Session(
        var state: QueueState,
        var repeatBefore: QueueRepeatMode?,
        val submit: (() -> Unit) -> Unit,
    )
    private var owner: Session? = null

    fun prepare(serverId: ServerId, submit: (() -> Unit) -> Unit) {
        check(owner == null)
        val state = load(serverId)
        owner = Session(state, state.station?.let { repeatModeToCarry(serverId) }, submit)
    }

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
        owner?.let { return it.state }
        val writes = QueueTableWrites.current()
        activeRead?.takeIf { it.writes == writes }?.let { return it.state }
        return database.transactionWithResult {
            val state = activeServerId()?.let(::load)
            afterCommit { activeRead = ActiveRead(writes, state) }
            state
        }
    }

    private fun <T> countedWrite(block: () -> T): T = try {
        block()
    } finally {
        QueueTableWrites.record()
    }

    // On a synchronous store, read the old order and change its rows in the same transaction.
    // An owner serializes edits itself. Only the resulting SQL goes to the writer.
    private fun <T> edit(serverId: ServerId, change: (QueueState) -> T): T =
        if (owner == null) database.transactionWithResult { change(load(serverId)) }
        else change(load(serverId))

    private fun write(block: () -> Unit) {
        val commit = { countedWrite { database.transaction { block() } } }
        owner?.submit?.invoke(commit) ?: commit()
    }

    private fun QueueState.reordered(
        playback: List<QueueEntry>,
        original: List<QueueEntry> = if (shuffleState == QueueShuffleState.Enabled) order.original else playback,
    ): QueueState {
        val updated = QueueOrder(serverId, playback, original)
        return copy(order = updated, currentIndex = currentIndex?.let { updated.positions.getValue(entries[it].queueEntryId) })
    }

    fun replaceQueue(state: QueueState, original: List<QueueEntry> = state.order.original, activate: Boolean = false) {
        val ordered = if (original === state.order.original) state else state.reordered(state.entries, original)
        writeQueue(ordered, replacesStation = true, activate = activate)
    }

    /** The repeat mode to carry into the next queue: a station plays straight through without changing it. */
    fun repeatModeToCarry(serverId: ServerId): QueueRepeatMode =
        owner?.let {
            check(it.state.serverId == serverId)
            it.repeatBefore ?: it.state.repeatMode
        } ?: database.queueQueries.selectRepeatBeforeStation(serverId.value).executeAsOneOrNull()
            ?.let { queueRepeatMode(it.station_repeat_before ?: it.repeat_mode) } ?: QueueRepeatMode.Off

    /**
     * Adds a station's next page at the end and moves its place, together: a process that ends
     * between the two would otherwise hear the page twice or never. Nothing already queued moves.
     */
    fun appendStationPage(serverId: ServerId, entries: List<QueueEntry>, session: String, nextOffset: Int): QueueState {
        require(entries.all { it.providerItemId.providerInstanceId == serverId.value })
        val state = load(serverId)
        val start = state.entries.size.toLong()
        val added = entries.toList()
        val playback = state.entries + added
        val original = if (state.shuffleState == QueueShuffleState.Enabled) state.order.original + added else playback
        val updated = state.reordered(playback, original).copy(
            station = state.station?.copy(session = session, nextOffset = nextOffset),
        )
        owner?.state = updated
        write {
            added.forEachIndexed { offset, entry -> insertEntry(serverId, entry, start + offset, start + offset) }
            database.queueQueries.advanceQueueStation(session, nextOffset.toLong(), serverId.value)
        }
        return updated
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
        val original = state.order.original.with(entries, QueueEntry::queueEntryId)
        val shuffled = state.shuffleState == QueueShuffleState.Enabled
        val playback = if (shuffled) state.entries.with(entries.shuffled(random), QueueEntry::queueEntryId) else original
        return writeQueue(state.reordered(playback, original))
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
        val original = state.order.original.toMutableList()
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
        return writeQueue(state.reordered(if (shuffled) heard else original, original))
    }

    /** The queue stops being a station and keeps its entries. */
    fun endStation(serverId: ServerId): QueueState {
        val repeatMode = repeatModeToCarry(serverId)
        val updated = load(serverId).copy(repeatMode = repeatMode, station = null)
        owner?.let {
            it.state = updated
            it.repeatBefore = null
        }
        write {
            updateState(updated)
            database.queueQueries.setQueueStation(null, null, null, null, null, null, serverId.value)
        }
        return updated
    }

    /** A change of order and the AutoPlay picks it displaces are one edit. */
    fun removeUpcomingAutoplay(serverId: ServerId, repeat: QueueRepeatMode? = null, shuffle: Random? = null) {
        val state = load(serverId)
        val mode = repeat ?: state.repeatMode
        val prefix = state.currentIndex?.plus(1) ?: 0
        val turningOn = shuffle != null && state.shuffleState == QueueShuffleState.Disabled
        val drop = state.entries.subList(prefix, state.entries.size).filter { it.addedBy == QueueAddedBy.Autoplay }
            .mapTo(mutableSetOf()) { it.queueEntryId }
        if (!turningOn && drop.isEmpty()) {
            if (mode != state.repeatMode) setRepeatMode(serverId, mode)
            return
        }
        val kept = if (drop.isEmpty()) state.entries else state.entries.filterNot { it.queueEntryId in drop }
        val original = if (state.shuffleState == QueueShuffleState.Disabled) kept
            else state.order.original.filterNot { it.queueEntryId in drop }
        val playback = if (!turningOn) kept else kept.take(prefix) + kept.drop(prefix).shuffled(checkNotNull(shuffle))
        writeQueue(state.reordered(playback, original).copy(
            repeatMode = mode,
            shuffleState = if (turningOn) QueueShuffleState.Enabled else state.shuffleState,
        ))
    }

    fun enableShuffle(serverId: ServerId, random: Random = Random.Default): QueueState {
        removeUpcomingAutoplay(serverId, shuffle = random)
        return load(serverId)
    }

    fun disableShuffle(serverId: ServerId): QueueState {
        val state = load(serverId)
        if (state.shuffleState == QueueShuffleState.Disabled) return state
        return writeQueue(state.reordered(state.order.original).copy(shuffleState = QueueShuffleState.Disabled))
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
        return edit(serverId) { state ->
            val added = entries.toList()
            val shuffled = state.shuffleState == QueueShuffleState.Enabled
            val at = beforeEntryId?.let { state.order.positions[it] }
                ?: insertionIndex(state.currentIndex, state.entries.size, mode)
            val original = state.order.original
            val originalAt = when {
                !shuffled -> at
                mode == QueueInsertionMode.PlayNext && state.currentIndex != null ->
                    original.indexOf(state.entries[state.currentIndex]) + 1
                else -> original.size
            }
            val playback = state.entries.toMutableList().apply { addAll(at, added) }
            val updated = state.reordered(playback, if (!shuffled) playback else original.toMutableList().apply {
                addAll(originalAt, added)
            })
            // Synchronous stores retain their single batch replacement.
            if (owner == null) return@edit writeQueue(updated)
            owner?.state = updated
            write {
                val queries = database.queueQueries
                queries.insertQueueStateIfMissing(serverId.value)
                // Open each unique range from its far end before filling the gap.
                for (index in state.entries.lastIndex downTo at) {
                    place(state, state.entries[index], index + added.size)
                }
                if (shuffled) {
                    for (index in original.lastIndex downTo originalAt) {
                        moveOriginal(serverId, original[index], index + added.size)
                    }
                }
                added.forEachIndexed { offset, entry ->
                    insertEntry(serverId, entry, (originalAt + offset).toLong(), (at + offset).toLong())
                }
                saveCurrent(state, updated.currentIndex)
            }
            updated
        }
    }

    fun remove(serverId: ServerId, queueEntryId: QueueEntryId): QueueState =
        removeAll(serverId, setOf(queueEntryId)) ?: load(serverId)

    fun removeAll(serverId: ServerId, queueEntryIds: Set<QueueEntryId>): QueueState? = edit(serverId) { state ->
        val current = state.currentIndex?.let { state.entries[it].queueEntryId }
        val removed = queueEntryIds.filterTo(mutableSetOf()) { it != current && it in state.order.positions }
        if (removed.isEmpty()) return@edit null
        val shuffled = state.shuffleState == QueueShuffleState.Enabled
        val playback = state.entries.filterNot { it.queueEntryId in removed }
        val original = if (shuffled) state.order.original.filterNot { it.queueEntryId in removed } else playback
        val updated = state.reordered(playback, original)
        owner?.state = updated
        write {
            removed.forEach { deleteEntry(serverId, it) }
            // Fill gaps from the front. Without shuffle each move closes both gaps.
            playback.forEachIndexed { index, entry ->
                if (entry !== state.entries[index]) place(state, entry, index)
            }
            if (shuffled) original.forEachIndexed { index, entry ->
                if (entry !== state.order.original[index]) moveOriginal(serverId, entry, index)
            }
            saveCurrent(state, updated.currentIndex)
        }
        updated
    }

    private fun deleteEntry(serverId: ServerId, id: QueueEntryId) {
        if (database.queueQueries.deleteQueueEntry(serverId.value, id.value).value != 1L) throw QueueRowMissing()
    }

    private fun moveOriginal(serverId: ServerId, entry: QueueEntry, position: Int) {
        if (database.queueQueries.moveOriginalQueueEntry(position.toLong(), serverId.value, entry.queueEntryId.value).value != 1L) throw QueueRowMissing()
    }

    private fun saveCurrent(state: QueueState, index: Int?) {
        if (index != state.currentIndex) {
            if (database.queueQueries.updateQueuePosition(index?.toLong(), state.serverId.value).value != 1L) throw QueueRowMissing()
        }
    }

    /**
     * Moves one entry to [toIndex] in the order the listener sees (§14.2). While shuffled only the
     * playback order moves: the original order is what turning shuffle off restores, and a reorder
     * made inside a shuffle is not a statement about the album's order. The current entry keeps
     * its identity, so the current index follows it rather than staying on a number.
     */
    fun move(serverId: ServerId, queueEntryId: QueueEntryId, toIndex: Int): QueueState = edit(serverId) { state ->
        val from = requireNotNull(state.order.positions[queueEntryId]) { "Unknown queue entry" }
        require(toIndex in state.entries.indices) { "Move target outside the queue" }
        if (from == toIndex) return@edit state
        val updated = state.reordered(state.entries.toMutableList().apply { add(toIndex, removeAt(from)) })
        owner?.state = updated
        write {
            val step = if (from < toIndex) 1 else -1
            fun placeAt(index: Int, position: Int) = place(state, state.entries[index], position)
            // Park the lifted entry just past the end, then fill the gap one neighbour at a time.
            placeAt(from, state.entries.size)
            var gap = from
            while (gap != toIndex) {
                placeAt(gap + step, gap)
                gap += step
            }
            placeAt(from, toIndex)
            saveCurrent(state, updated.currentIndex)
        }
        updated
    }

    fun moveAll(serverId: ServerId, queueEntryIds: Set<QueueEntryId>, beforeEntryId: QueueEntryId?) = edit(serverId) { state ->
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

    /** A shared queue names the new order of the songs both listeners have. */
    fun arrangeUpcoming(serverId: ServerId, queueEntryIds: List<QueueEntryId>) = edit(serverId) { state ->
        val first = state.currentIndex?.plus(1) ?: 0
        val upcoming = state.entries.drop(first).associateBy(QueueEntry::queueEntryId).toMutableMap()
        val moved = queueEntryIds.mapNotNull { upcoming.remove(it) }
        moveBlock(state, first, moved, upcoming.values.toList(), gap = 0)
    }

    private fun moveBlock(state: QueueState, first: Int, moved: List<QueueEntry>, rest: List<QueueEntry>, gap: Int) {
        if (moved.indices.all { state.entries[first + gap + it] == moved[it] }) return
        owner?.state = state.reordered(state.entries.take(first) + rest.take(gap) + moved + rest.drop(gap))
        write {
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
    }

    private fun place(state: QueueState, entry: QueueEntry, position: Int) {
        val queries = database.queueQueries
        val changed = if (state.shuffleState == QueueShuffleState.Enabled) {
            queries.moveShuffledQueueEntry(position.toLong(), state.serverId.value, entry.queueEntryId.value)
        } else {
            queries.moveQueueEntry(position.toLong(), state.serverId.value, entry.queueEntryId.value)
        }
        if (changed.value != 1L) throw QueueRowMissing()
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
    fun renewStation(serverId: ServerId, session: String): QueueState =
        removeUpcoming(serverId, endingStation = false, renewal = session)

    private fun removeUpcoming(serverId: ServerId, endingStation: Boolean, renewal: String? = null): QueueState {
        val state = load(serverId)
        val upcoming = state.currentIndex?.plus(1) ?: 0
        val playback = state.entries.filterIndexed { index, entry ->
            index < upcoming || renewal != null && (entry.addedBy == QueueAddedBy.PlayNext || entry.addedBy == QueueAddedBy.AddToQueue)
        }
        if (playback.size == state.entries.size && renewal == null) return if (endingStation) endStation(serverId) else state
        val original = if (state.shuffleState == QueueShuffleState.Disabled) playback else {
            val keep = playback.mapTo(mutableSetOf(), QueueEntry::queueEntryId)
            state.order.original.filter { it.queueEntryId in keep }
        }
        val updated = state.reordered(playback, original)
        return when {
            endingStation -> writeQueue(updated.copy(repeatMode = repeatModeToCarry(serverId), station = null), replacesStation = true)
            renewal != null -> writeQueue(updated.copy(station = state.station?.copy(session = renewal, nextOffset = 0)), replacesStation = true)
            else -> writeQueue(updated)
        }
    }

    fun setCurrentIndex(serverId: ServerId, currentIndex: Int?): QueueState {
        val entryId = currentIndex?.let { load(serverId).entries[it].queueEntryId }
        return setCurrentEntry(serverId, entryId) ?: load(serverId)
    }

    fun setCurrentEntry(serverId: ServerId, entryId: QueueEntryId?): QueueState? {
        owner?.let { session ->
            val state = load(serverId)
            val index = entryId?.let { state.order.positions[it] ?: return null }
            val updated = state.copy(currentIndex = index)
            session.state = updated
            write {
                if (entryId == null) database.queueQueries.insertQueueStateIfMissing(serverId.value)
                saveCurrent(state, index)
            }
            return updated
        }
        val writes = QueueTableWrites.current()
        val cached = activeRead?.takeIf { it.writes == writes && it.state?.serverId == serverId }?.state
        var committed = false
        val updated = countedWrite {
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

    fun setRepeatMode(serverId: ServerId, repeatMode: QueueRepeatMode): QueueState =
        saveState(load(serverId).copy(repeatMode = repeatMode))

    private fun saveState(updated: QueueState): QueueState {
        owner?.state = updated
        write {
            database.queueQueries.insertQueueStateIfMissing(updated.serverId.value)
            updateState(updated)
        }
        return updated
    }

    override fun load(serverId: ServerId): QueueState {
        owner?.let { check(it.state.serverId == serverId); return it.state }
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
        val source = if (shuffled) original.map(StoredQueueEntry::entry) else entries
        return QueueState(
            order = QueueOrder(serverId, entries, source),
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
        owner?.state?.serverId ?: database.queueQueries.selectActiveServerId().executeAsOneOrNull()?.let(::ServerId)

    override fun activate(serverId: ServerId) {
        owner?.let { check(it.state.serverId == serverId) }
        write {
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

    private fun writeQueue(state: QueueState, replacesStation: Boolean = false, activate: Boolean = false): QueueState {
        val serverId = state.serverId
        val station = state.station
        val repeatBefore = if (replacesStation && station != null) repeatModeToCarry(serverId) else null
        owner?.let {
            check(it.state.serverId == serverId)
            it.state = state
            if (replacesStation) it.repeatBefore = repeatBefore
        }
        write {
            val queries = database.queueQueries
            queries.insertQueueStateIfMissing(serverId.value)
            if (replacesStation) {
                queries.setQueueStation(
                    station?.source?.storageValue, station?.id, station?.title, station?.session,
                    station?.nextOffset?.toLong(), repeatBefore?.storageValue, serverId.value,
                )
            }
            queries.deleteQueueEntries(serverId.value)
            state.order.original.forEachIndexed { index, entry ->
                insertEntry(serverId, entry, index.toLong(), state.order.positions.getValue(entry.queueEntryId).toLong())
            }
            updateState(state)
            if (activate) queries.activateQueue(serverId.value)
        }
        return state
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
