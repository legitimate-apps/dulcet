package com.legitimateapps.dulcet.core

import android.content.Context
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.first

/** Authorizes saved server identity after negotiation or account-form replacement consent. */
public object AndroidServerIdentity {
    private val mutableVerified = kotlinx.coroutines.flow.MutableStateFlow<Set<String>>(emptySet())
    public val verified: kotlinx.coroutines.flow.StateFlow<Set<String>> = mutableVerified
    private val validationLock = Any()
    private val generations = mutableMapOf<String, Long>()
    // Routine probes do not retire accepted work. A rejection or explicit consent does, including
    // reject→accept while an older HTTP reply is held on another dispatcher.
    private val authorizationEpochs = mutableMapOf<String, Long>()
    internal fun authorizationEpoch(id: String): Long? = synchronized(validationLock) {
        if (id in rejected) null else authorizationEpochs[id] ?: 0L
    }
    /** Reader-owner writes only; never acquire the composition registry or suspend in [apply]. */
    internal fun applyRejection(id: String, epoch: Long, apply: () -> Unit): Boolean = synchronized(validationLock) {
        if (id !in rejected || authorizationEpochs[id] != epoch) false
        else { apply(); true }
    }
    internal fun rejectionEpoch(id: String): Long? = synchronized(validationLock) {
        if (id in rejected) authorizationEpochs[id] else null
    }
    private fun retireAuthorization(id: String) {
        authorizationEpochs[id] = (authorizationEpochs[id] ?: 0L) + 1
    }
    private val validating = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Int>>(emptyMap())
    /** Waits only for probes already in flight; it never chooses Connect or authenticates by itself. */
    public suspend fun awaitValidation(id: String) { validating.first { (it[id] ?: 0) == 0 } }
    internal fun isBeingChecked(id: String): Boolean = (validating.value[id] ?: 0) > 0
    /** A background reader may have learned stronger lineage than a legacy credential contains. */
    public fun acceptedIdentity(context: Context, id: String, fallback: String): String {
        val store = DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
        return try { ServerIdentityStore(store.database).read(id).ifEmpty { fallback } } finally { store.close() }
    }
    /**
     * Before asking to replace a saved account whose server answers with another identity: null when
     * it still holds the library this device knows and the identity is accepted (`ServerIdentityGate`),
     * `ServerIdentityChanged` for another library, any other error when the server did not say.
     * [signedInTo] is the server that has just let the person in: only that one is asked about the songs.
     */
    public suspend fun checkLibrary(context: Context, id: String, savedIdentity: String,
        request: AccountConnectionRequest, signedInTo: String): DomainError? {
        seed(context, id, savedIdentity)
        val store = DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
        return try { ServerIdentityGate(store.database, id, request, signedInTo).validate() } finally { store.close() }
    }
    /** The person kept the local data of an account whose server holds another library: look afresh next time. */
    public fun libraryQuestionAnswered(id: String) { OtherLibraries.forget(id) }
    private fun nextGeneration(id: String): Long = ((generations[id] ?: 0) + 1).also { generations[id] = it }
    private val rejected = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val seeded = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    public fun seed(context: Context, id: String, identity: String) {
        if (id in seeded) return
        val store = DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
        try {
            val identities = ServerIdentityStore(store.database)
            store.database.transaction {
                if (identities.read(id).isEmpty()) identities.accept(id, identity)
            }
            seeded += id
        } finally { store.close() }
    }
    public fun requireValidation(id: String) { synchronized(validationLock) {
        nextGeneration(id)
        mutableVerified.update { it - id }
    } }
    internal fun isRejected(id: String): Boolean = id in rejected
    public fun isVerified(id: String): Boolean = id in mutableVerified.value && !isRejected(id)
    private fun preservesVerified(error: DomainError): Boolean =
        error == DomainError.Transport.Unreachable ||
            error == DomainError.Transport.Timeout ||
            error == DomainError.Transport.Cancelled
    internal suspend fun validate(
        id: String,
        // Narrow race-test seam after the decision lock, before registry lookup and dispatch.
        beforeRejectedNotification: suspend () -> Unit = {},
        validation: suspend () -> DomainError?,
    ): DomainError? {
        val generation = synchronized(validationLock) {
            // An independent background probe does not revoke established contact while in flight.
            // New connections explicitly requireValidation; each ID-using worker still gates its own batch.
            validating.update { it + (id to ((it[id] ?: 0) + 1)) }
            nextGeneration(id)
        }
        try {
            val error = validation()
            var restored = false
            var rejectedEpoch: Long? = null
            val outcome = synchronized(validationLock) {
                if (generations[id] != generation) {
                    if (id in rejected) DomainError.Protocol.ServerIdentityChanged else DomainError.Transport.Cancelled
                } else {
                    if (error == DomainError.Protocol.ServerIdentityChanged && rejected.add(id)) {
                        retireAuthorization(id)
                        rejectedEpoch = authorizationEpochs.getValue(id)
                    }
                    if (error == null) {
                        // The current probe authenticated saved lineage. Reopen with a new lifetime,
                        // never the token captured by work started before rejection. Older probes
                        // cannot reach this branch; ordinary matching probes keep accepted work valid.
                        restored = rejected.remove(id)
                        if (restored) retireAuthorization(id)
                        mutableVerified.update { it + id }
                    } else if (!preservesVerified(error)) mutableVerified.update { it - id }
                    if (id in rejected) DomainError.Protocol.ServerIdentityChanged else error
                }
            }
            // Do not acquire the composition registry's lock while holding the gate's lock.
            if (restored) AndroidDownloadController.resumeAfterRejection(id)
            val epoch = rejectedEpoch ?: return outcome
            beforeRejectedNotification()
            AndroidLibraryReader.currentFor(id)?.rejectServerIdentity(epoch)
            // Only rejection has this second delivery phase. Do not invalidate ordinary successful
            // probes merely because a later background probe starts after they publish acceptance.
            return synchronized(validationLock) {
                if (generations[id] == generation) outcome
                else if (id in rejected) DomainError.Protocol.ServerIdentityChanged else DomainError.Transport.Cancelled
            }
        } catch (failure: Throwable) {
            synchronized(validationLock) {
                if (generations[id] == generation &&
                    failure !is java.io.IOException &&
                    failure !is kotlinx.coroutines.CancellationException) {
                    mutableVerified.update { it - id }
                }
            }
            throw failure
        } finally {
            synchronized(validationLock) {
                validating.update { counts ->
                    val remaining = (counts[id] ?: 1) - 1
                    if (remaining == 0) counts - id else counts + (id to remaining)
                }
            }
        }
    }
    private val downloads = java.util.concurrent.ConcurrentHashMap<String, DownloadChecks>()
    internal fun downloadChecks(id: String): DownloadChecks = downloads.getOrPut(id) { DownloadChecks() }

    public fun rememberDownloadAccess(context: Context, id: String, allowed: Boolean) {
        runCatching {
            val store = DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
            try { DownloadAccess(store.database.libraryDepthQueries, id).remember(allowed) }
            finally { store.close() }
        }
        downloadChecks(id).answered(allowed)
        AndroidDownloadController.downloadAccessChanged(id, allowed)
    }

    public fun accept(context: Context, providerInstanceId: String, identity: String, continuesSavedAccount: Boolean = false) {
        val generation = synchronized(validationLock) {
            if (!continuesSavedAccount || providerInstanceId in rejected) retireAuthorization(providerInstanceId)
            nextGeneration(providerInstanceId)
        }
        val store = DulcetDriverFactory(context.applicationContext).openDulcetDatabase()
        try {
            ServerIdentityStore(store.database).accept(providerInstanceId, identity)
            val restored = synchronized(validationLock) {
                if (generations[providerInstanceId] != generation) false else {
                    val wasRejected = rejected.remove(providerInstanceId)
                    mutableVerified.update { it + providerInstanceId }
                    wasRejected
                }
            }
            if (restored) AndroidDownloadController.resumeAfterRejection(providerInstanceId)
        }
        finally { store.close() }
    }
}
