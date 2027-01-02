package com.legitimateapps.dulcet.core

import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** A service can disappear while its last write is queued. Its successor opens on the same lane. */
public class AndroidPlaybackStorage private constructor(
    internal val store: DulcetDatabaseStore,
    context: Context,
    account: PlaybackEndpointAccount,
) : AutoCloseable {
    private val serverId = ServerId(account.providerInstanceId)
    internal val artwork = AndroidArtworkRepository(context, account)
    internal val prefetchDir = java.io.File(context.cacheDir, "dulcet-prefetch")
    private var queueChanges = mutableListOf<() -> Unit>()
    private var changes = mutableListOf<() -> Unit>()
    private var committed: CompletableDeferred<Boolean>? = null
    internal val queues = PersistentQueueStore(store.database).apply { prepare(serverId) { queueChanges.add(it) } }
    internal val currentTrack = queues.loadActive()?.let { state ->
        val rawId = state.currentIndex?.let { state.entries[it].providerItemId.rawId } ?: return@let null
        val row = store.database.seenCacheQueries.selectTrack(serverId.value, rawId).executeAsOneOrNull()
            ?.takeUnless { it.title.isNullOrBlank() || it.gone != 0L || it.metadata_missing != 0L } ?: return@let null
        AndroidTrack(serverId.value, rawId, row.title.orEmpty(), row.artist_name, row.album_title,
            row.duration_milliseconds, row.artwork_key, row.album_raw_id, artistRawId = row.artist_raw_id,
            trackGainDb = row.track_gain_db, trackPeak = row.track_peak)
    }
    private val positions = store.database.resumePositionQueries.selectPositions(serverId.value) { id, ms ->
        id to ms.milliseconds
    }.executeAsList().toMap().toMutableMap()
    private val saved = PersistentResumePositionStore(store.database)
    internal val resumes = object : ResumePositionStore {
        override fun restore(itemId: ProviderItemId) = positions[itemId.rawId]
        override fun save(itemId: ProviderItemId, position: Duration) {
            positions[itemId.rawId] = position
            changes.add { saved.save(itemId, position) }
        }
        override fun clear(itemId: ProviderItemId) {
            positions.remove(itemId.rawId)
            changes.add { saved.clear(itemId) }
        }
    }

    internal fun activate(account: PlaybackEndpointAccount) {
        check(account.providerInstanceId == serverId.value)
        queues.activate(serverId)
    }

    internal fun record(write: () -> Unit) { changes.add(write) }

    internal fun commit(): Deferred<Boolean>? {
        if (changes.isEmpty() && queueChanges.isEmpty()) return committed
        val edits = queueChanges
        val order = if (edits.isEmpty()) null else queues.loadActive()
        queueChanges = mutableListOf()
        val batch = changes
        changes = mutableListOf()
        val done = CompletableDeferred<Boolean>()
        committed = done
        submit(done) {
            try {
                store.database.transaction {
                    edits.forEach { it() }
                    batch.forEach { it() }
                }
            } catch (failure: Exception) {
                if (order == null || !failure.isConstraint()) throw failure
                // A delta can no longer address its rows. Rebuild from this edit's immutable order.
                store.database.transaction {
                    PersistentQueueStore(store.database).replaceQueue(order, activate = true)
                    batch.forEach { it() }
                }
            }
        }
        return done
    }

    /** A device that can't save, for example a full one, still plays: the write is retried behind the music. */
    internal suspend fun awaitCommit() { committed?.let { withTimeoutOrNull(2_000) { it.await() } } }

    override fun close() {
        commit()
        submit { store.close() }
    }

    public companion object {
        // A slow credential read or a library lookup must not queue ahead of a tap.
        public val accountDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
        public val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
        private val writes = CoroutineScope(SupervisorJob() + dispatcher)
        // Keep the failed transaction at the head. Later edits depend on exactly those rows.
        private class Write(val done: CompletableDeferred<Boolean>?, val save: () -> Unit)
        private val pending = ArrayDeque<Write>()
        private val full = kotlinx.coroutines.flow.MutableStateFlow(false)
        public val lacksSpace: kotlinx.coroutines.flow.StateFlow<Boolean> = full

        private fun Throwable.isConstraint() = generateSequence(this) { it.cause }.any {
            it is android.database.sqlite.SQLiteConstraintException || it is QueueRowMissing
        }
        private var retry: Job? = null

        internal fun submit(done: CompletableDeferred<Boolean>? = null, write: () -> Unit) {
            writes.launch {
                pending.addLast(Write(done, write))
                flush()
            }
        }

        public fun flushPending() {
            writes.launch { flush() }
        }

        private fun flush(): Boolean {
            while (pending.isNotEmpty()) {
                val write = pending.first()
                try {
                    write.save()
                } catch (failure: Exception) {
                    full.value = failure.isNoSpaceError()
                    // Give an interrupted transaction another chance before the next write.
                    if (!full.value && failure.isConstraint() && pending.size > 1) {
                        android.util.Log.e("PlaybackStorage", "Could not save a playback change")
                        pending.removeFirst().done?.complete(false)
                        continue
                    }
                    if (retry == null) retry = writes.launch {
                        delay(5_000)
                        retry = null
                        flush()
                    }
                    return false
                }
                pending.removeFirst().done?.complete(true)
            }
            full.value = false
            retry?.cancel()
            retry = null
            return true
        }

        private val closing = mutableSetOf<Job>()

        internal fun closeAfter(waitFor: Job?, store: DulcetDatabaseStore) {
            if (waitFor == null) {
                submit { store.close() }
                return
            }
            writes.launch {
                val shutdown = checkNotNull(coroutineContext[Job])
                closing.add(shutdown)
                try {
                    waitFor.join()
                } finally {
                    closing.remove(shutdown)
                }
                pending.addLast(Write(null) { store.close() })
                flush()
            }
        }

        public suspend fun drain(): Boolean = withContext(dispatcher) {
            while (closing.isNotEmpty()) closing.first().join()
            flush()
        }

        /** Called on [dispatcher]. Activation waits until the service validates the saved record again. */
        public fun read(context: Context, account: PlaybackEndpointAccount): AndroidPlaybackStorage {
            check(flush())
            context.getSharedPreferences("listening-session", Context.MODE_PRIVATE).all
            context.getSharedPreferences(SoundCheck.PREFERENCES_NAME, Context.MODE_PRIVATE).all
            val store = DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
            return try { AndroidPlaybackStorage(store, context.applicationContext, account) }
            catch (failure: Throwable) { store.close(); throw failure }
        }
    }
}
