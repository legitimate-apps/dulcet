package com.legitimateapps.dulcet.core

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** A service can disappear while its last write is queued. Its successor opens on the same lane. */
public class AndroidPlaybackStorage private constructor(
    internal val store: DulcetDatabaseStore,
    private val serverId: ServerId,
) : AutoCloseable {
    internal val queues = PersistentQueueStore(store.database).apply { prepare(serverId, ::submit) }
    private val positions = store.database.resumePositionQueries.selectPositions(serverId.value) { id, ms ->
        id to ms.milliseconds
    }.executeAsList().toMap().toMutableMap()
    private val saved = PersistentResumePositionStore(store.database)
    internal val resumes = object : ResumePositionStore {
        override fun restore(itemId: ProviderItemId) = positions[itemId.rawId]
        override fun save(itemId: ProviderItemId, position: Duration) {
            positions[itemId.rawId] = position
            submit { saved.save(itemId, position) }
        }
        override fun clear(itemId: ProviderItemId) {
            positions.remove(itemId.rawId)
            submit { saved.clear(itemId) }
        }
    }

    internal fun activate(account: PlaybackEndpointAccount) {
        check(account.providerInstanceId == serverId.value)
        queues.activate(serverId)
    }

    override fun close() = submit { store.close() }

    public companion object {
        public val dispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)
        private val writes = CoroutineScope(SupervisorJob() + dispatcher)
        internal fun submit(write: () -> Unit) { writes.launch { write() } }
        public suspend fun drain() = withContext(dispatcher) { Unit }

        /** Called on [dispatcher]. Activation waits until the service validates the saved record again. */
        public fun read(context: Context, account: PlaybackEndpointAccount): AndroidPlaybackStorage {
            context.getSharedPreferences("listening-session", Context.MODE_PRIVATE).all
            context.getSharedPreferences(SoundCheck.PREFERENCES_NAME, Context.MODE_PRIVATE).all
            val store = DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
            return try { AndroidPlaybackStorage(store, ServerId(account.providerInstanceId)) }
            catch (failure: Throwable) { store.close(); throw failure }
        }
    }
}
