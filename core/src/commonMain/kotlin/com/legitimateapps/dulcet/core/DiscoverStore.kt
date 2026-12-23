package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/** [sent]: a request carrying it may have reached the server. [failures]: answers in a row that did not apply it. */
internal data class StoredWishIntent(val mutation: WishMutation, val rowKey: String, val targetKey: String,
    val status: String, val error: DiscoverFailure?, val sent: Boolean = true, val failures: Int = 0)

/** Confined to the account's database owner. Protected intent/receipts never participate in LRU. */
internal class DiscoverStore(
    private val database: DulcetDatabase,
    val serverId: String,
    private val wall: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    private val jsonLimit: Long = 16L * 1024 * 1024,
    private val artworkLimit: Long = 32L * 1024 * 1024,
) {
    private val cache get() = database.discoverQueries
    private val wishes get() = database.wishlistQueries
    init { require(serverId.isNotBlank() && jsonLimit >= 0 && artworkLimit >= 0) }

    fun nextIssue(): Long = database.transactionWithResult {
        wishes.ensureClock(serverId)
        val old = wishes.selectClock(serverId).executeAsOne()
        check(old.last_sequence < Long.MAX_VALUE)
        (old.last_sequence + 1).also { wishes.updateClock(old.last_action_time, it, serverId) }
    }
    fun nextActionTime(): Long = database.transactionWithResult {
        wishes.ensureClock(serverId)
        val old = wishes.selectClock(serverId).executeAsOne()
        check(old.last_action_time < Long.MAX_VALUE)
        maxOf(wall(),old.last_action_time + 1).also { wishes.updateClock(it,old.last_sequence,serverId) }
    }
    fun hasRead(key: String): Boolean = cache.hasRead(serverId,key).executeAsOneOrNull() != null
    fun read(key: String): ByteArray? = database.transactionWithResult {
        val row = cache.selectRead(serverId,key).executeAsOneOrNull() ?: return@transactionWithResult null
        cache.touchRead(nextIssue(),serverId,key)
        row.payload
    }
    fun putRead(key: String, bytes: ByteArray, artwork: Boolean, issue: Long) = database.transaction {
        val old = cache.selectRead(serverId,key).executeAsOneOrNull()
        if (old != null && old.issue_seq >= issue) return@transaction
        val kind = if (artwork) 1L else 0L
        cache.upsertRead(serverId,key,bytes,kind,issue,nextIssue())
        val ceiling = if (artwork) artworkLimit else jsonLimit
        while (cache.readBytes(serverId,kind).executeAsOne() > ceiling) {
            cache.deleteRead(serverId,cache.oldestRead(serverId,kind).executeAsOne())
        }
    }
    fun snapshot(filter: WishFilter): WishListSnapshot? = wishes.selectSnapshot(serverId,Json.encodeToString(filter))
        .executeAsOneOrNull()?.let { Json.decodeFromString<WishListSnapshot>(it.payload) }
    fun replaceSnapshot(filter: WishFilter, snapshot: WishListSnapshot, issue: Long) = database.transaction {
        val key=Json.encodeToString(filter)
        val old=wishes.selectSnapshot(serverId,key).executeAsOneOrNull()
        if (old == null || old.issue_seq < issue) wishes.upsertSnapshot(serverId,key,Json.encodeToString(snapshot),issue)
    }
    fun intents(): List<StoredWishIntent> = wishes.selectIntents(serverId).executeAsList().map {
        // The error column of a pending row holds its delivery so far, since it has no error yet. A row
        // written before that was recorded holds nothing there, and may have been sent.
        val pending=it.status=="pending"
        StoredWishIntent(Json.decodeFromString(it.payload),it.row_key,it.target_key,it.status,
            if(pending) null else it.error?.let { code -> DiscoverFailure(code,null,false) },
            sent=!pending || it.error!=UNSENT,failures=if(pending) it.error?.removePrefix(SENT)?.toIntOrNull() ?: 0 else 0)
    }
    /** Recorded before the request goes out, so a wish whose answer is lost is never taken for unsent. */
    fun markSent(intent: StoredWishIntent, failures: Int = intent.failures) =
        wishes.updateIntent("pending",SENT+failures,serverId,intent.mutation.operationId)
    /** A wish ended by a request this device cancelled was never refused: it waits to be sent, unless a later change replaced it. */
    fun requeueCancelled() = database.transaction {
        intents().groupBy { it.targetKey }.values.map { it.last() }
            .filter { it.status=="failed" && it.error?.code=="cancelled" }.forEach { markSent(it) }
    }
    fun pending(): List<StoredWishIntent> = intents().filter { it.status == "pending" }
    fun pendingCount(): Long? = try { wishes.countPending(serverId).executeAsOne() } catch (_: Exception) { null }

    suspend fun enqueue(mutation: WishMutation, rowKey: String = defaultKey(mutation), targetKey: String = mutationTarget(mutation)): DiscoverResult<WishEnqueued> {
        currentCoroutineContext().ensureActive()
        return try { insert(mutation,rowKey,targetKey) }
          catch (cancelled: CancellationException) { throw cancelled }
          catch (_: Exception) { DiscoverResult.Failed(DiscoverFailure("storage",null,true)) }
    }
    /** Saves [removals] and ends the adds in [ended] together, so no add is left to go out after all. */
    fun takeBack(removals: List<WishMutation.Remove>, rowKey: String, targetKey: String, ended: List<String>) = database.transaction {
        removals.forEach { check(insert(it,rowKey,targetKey) is DiscoverResult.Value) }
        ended.forEach { acknowledge(it,WishReceipt(applied=false,wish=null,removed=true)) }
    }
    private fun insert(mutation: WishMutation, rowKey: String, targetKey: String): DiscoverResult<WishEnqueued> =
            database.transactionWithResult {
                val payload=Json.encodeToString(mutation)
                val old=wishes.selectIntent(serverId,mutation.operationId).executeAsOneOrNull()
                if (old != null) {
                    if (Json.decodeFromString<WishMutation>(old.payload) != mutation) return@transactionWithResult DiscoverResult.Failed(DiscoverFailure("conflict",null,false))
                    return@transactionWithResult DiscoverResult.Value(WishEnqueued(mutation.operationId,old.row_key))
                }
                val ordinal=nextIssue()
                val actionTime=when(mutation) { is WishMutation.Add -> mutation.actionTimeMillis; is WishMutation.Remove -> mutation.actionTimeMillis; is WishMutation.Reject -> 0L }
                val clock=wishes.selectClock(serverId).executeAsOne()
                wishes.updateClock(maxOf(clock.last_action_time,actionTime),clock.last_sequence,serverId)
                wishes.insertIntent(serverId,mutation.operationId,rowKey,targetKey,payload,ordinal)
                wishes.updateIntent("pending",UNSENT,serverId,mutation.operationId)
                DiscoverResult.Value(WishEnqueued(mutation.operationId,rowKey))
            }
    fun acknowledge(operationId: String, receipt: WishReceipt) = database.transaction {
        // Retain immutable history so a late generation cannot hide an intentional re-add.
        wishes.upsertReceipt(serverId,operationId,receipt.wish?.id,Json.encodeToString(receipt),nextIssue())
        wishes.updateIntent("acknowledged",null,serverId,operationId)
    }
    fun refuse(operationId: String, failure: DiscoverFailure) = wishes.updateIntent("failed",failure.code,serverId,operationId)
    fun receiptIssue(operationId: String): Long = wishes.selectReceipt(serverId,operationId).executeAsOneOrNull()?.issue_seq ?: 0
    fun snapshotIssue(filter: WishFilter): Long = wishes.selectSnapshot(serverId,Json.encodeToString(filter)).executeAsOneOrNull()?.issue_seq ?: 0
    fun knownWish(rowKey: String): DiscoverWish? {
        val listed=wishes.selectSnapshots(serverId).executeAsList().flatMap { Json.decodeFromString<WishListSnapshot>(it).items }
        return listed.firstOrNull { this.rowKey(it.id)==rowKey } ?: intents().firstOrNull {it.rowKey==rowKey}?.let {receipt(it.mutation.operationId)?.wish}
    }
    /** The live wish for [target] a list read last showed, unless its removal has been asked for. */
    fun knownWish(target: DiscoverTarget): DiscoverWish? {
        val removed=intents().mapNotNull { (it.mutation as? WishMutation.Remove)?.wishId }.toSet()
        return wishes.selectSnapshots(serverId).executeAsList().firstNotNullOfOrNull { payload ->
            Json.decodeFromString<WishListSnapshot>(payload).items.firstOrNull { it.target==target && it.id !in removed }
        }
    }
    fun receipt(operationId: String): WishReceipt? = wishes.selectReceipt(serverId,operationId).executeAsOneOrNull()?.let { Json.decodeFromString(it.payload) }
    fun rowKey(wishId: String): String = wishes.selectReceiptsForWish(serverId,wishId).executeAsList()
        .mapNotNull { receipt -> wishes.selectIntent(serverId,receipt.operation_id).executeAsOneOrNull() }
        .maxByOrNull { it.ordinal }?.row_key ?: "wish:$wishId"
    private fun defaultKey(mutation: WishMutation): String = when(mutation) {
        is WishMutation.Add -> "add:${mutation.operationId}"
        is WishMutation.Remove -> mutation.addOperationId?.let { "add:$it" } ?: rowKey(mutation.wishId ?: "")
        is WishMutation.Reject -> mutation.wishId?.let(::rowKey) ?: "reject:${mutation.operationId}"
    }
    private fun mutationTarget(mutation: WishMutation): String = when(mutation) {
        is WishMutation.Add -> discoverTargetKey(mutation.target)
        is WishMutation.Reject -> discoverTargetKey(mutation.target)
        is WishMutation.Remove -> intents().firstOrNull { it.mutation.operationId == mutation.addOperationId || (mutation.wishId != null && receipt(it.mutation.operationId)?.wish?.id == mutation.wishId) }?.targetKey ?: "wish:${mutation.wishId}"
    }
    private companion object {
        const val UNSENT="unsent"
        const val SENT="sent:"
    }
}
internal fun discoverTargetKey(target: DiscoverTarget): String = Json.encodeToString(target)
