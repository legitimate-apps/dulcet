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
    private var changes = mutableListOf<() -> Unit>()
    private var committed: CompletableDeferred<Unit>? = null
    internal val queues = PersistentQueueStore(store.database).apply { prepare(serverId) { changes.add(it) } }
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

    internal fun commit(): Deferred<Unit>? {
        if (changes.isEmpty()) return committed
        val batch = changes
        changes = mutableListOf()
        val done = CompletableDeferred<Unit>()
        committed = done
        submit {
            store.database.transaction { batch.forEach { it() } }
            done.complete(Unit)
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
        private val pending = ArrayDeque<() -> Unit>()
        private var retry: Job? = null

        internal fun submit(write: () -> Unit) {
            writes.launch {
                pending.addLast(write)
                if (pending.size == 1) flush()
            }
        }

        public fun flushPending() {
            writes.launch { flush() }
        }

        private fun flush(): Boolean {
            while (pending.isNotEmpty()) {
                try {
                    pending.first().invoke()
                } catch (_: Exception) {
                    if (retry == null) retry = writes.launch {
                        delay(5_000)
                        retry = null
                        flush()
                    }
                    return false
                }
                pending.removeFirst()
            }
            retry?.cancel()
            retry = null
            return true
        }

        private val closing = mutableSetOf<Job>()

        internal fun closeAfter(owner: Job, store: DulcetDatabaseStore) {
            writes.launch {
                val shutdown = checkNotNull(coroutineContext[Job])
                closing.add(shutdown)
                owner.join()
                closing.remove(shutdown)
                pending.addLast { store.close() }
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
