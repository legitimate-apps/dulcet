package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AccountConnectionResult
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.library.SavedAccountConnection
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch

internal object AccountEnrollment {
    private val jobs = mutableMapOf<String, Job>()

    @Synchronized fun cancel(id: String) { jobs.remove(id)?.cancel() }

    fun retry(store: AndroidAccountCredentialStore, id: String) {
        if (store.enrollmentDue(id)) start(store, id)
    }

    @Synchronized fun start(store: AccountCredentialStore, id: String, request: AccountConnectionRequest? = null) {
        if (id in jobs) return
        val job = afterwards.launch(Dispatchers.IO) {
            runCatching {
                val account = store.load()?.takeIf { it.id == id } ?: return@runCatching
                store.enrollConnections(account, request ?: account.request())
            }
        }
        jobs[id] = job
        job.invokeOnCompletion { synchronized(this) { jobs.remove(id, job) } }
    }
}

/** What connecting an account ended in. Carries no credential and no URL beyond the saved server's. */
public sealed interface AccountConnectOutcome {
    public data class Connected(val serverName: String, val normalizedBaseUrl: String) : AccountConnectOutcome
    /** [plainHttpAddress] as in [AccountConnectionResult.Failed]. */
    public data class Failed(val error: DomainError, val plainHttpAddress: String? = null) : AccountConnectOutcome
    public data object PersistenceFailed : AccountConnectOutcome
    /** The caller withdrew the attempt (cancelled, or replaced it) before it finished. Nothing was saved. */
    public data object Superseded : AccountConnectOutcome
}

/**
 * The one connect sequence every Android shell uses: the core connector decides, and only an
 * account it accepted is saved, using a server-confirmed canonical username when supplied. A save that fails leaves
 * nothing half-connected. Presentation, cancellation and field editing belong to the caller.
 */
public suspend fun connectAndSaveAccount(
    request: AccountConnectionRequest,
    connect: suspend (AccountConnectionRequest) -> AccountConnectionResult,
    store: AccountCredentialStore,
    stillWanted: () -> Boolean = { true },
    replacement: AccountReplacement? = null,
    checkLibrary: suspend (StoredAccount, AccountConnectionRequest, String) -> DomainError? = store::checkLibrary,
    /** [request]'s own device key at the address that gave it, when that is another one: there it can be ended for sure. */
    joined: AccountConnectionRequest? = null,
    /** Hears of every device key that nobody holds after this: one that wasn't saved, and one that another took the place of. */
    endKey: (AccountConnectionRequest) -> Unit = {},
): AccountConnectOutcome {
    // Preserve the selection snapshot across authentication. The confirmed canonical principal,
    // origin and server identity decide continuity; typed case and password refresh do not.
    val (previousActive, savedAccounts) = withContext(NonCancellable) {
        store.onStorage {
            val active = try { store.load() } catch (_: CredentialStoreException) { null }
            val accounts = try { store.savedAccounts() } catch (_: CredentialStoreException) { emptyList() }
            active to accounts
        }
    }
    var outcome: AccountConnectOutcome? = null
    try {
        if (!stillWanted()) return AccountConnectOutcome.Superseded
        return connectAndSave(request, connect, store, stillWanted, replacement, checkLibrary, previousActive, savedAccounts).also { outcome = it }
    } finally {
        // The key just saved is held. The server may also just be out of reach; then it is tried again from the form.
        val goesOn = outcome is AccountConnectOutcome.Connected || (outcome as? AccountConnectOutcome.Failed)?.error is DomainError.Transport
        val keys = ((savedAccounts + listOfNotNull(previousActive)).map(StoredAccount::request) + request)
            .filter { isDeviceKey(it.password) && !(goesOn && it == request) }.distinct()
        suspend fun endUnusedKeys() {
            val held = readingSaved { heldKeys(store) } ?: return
            keys.filterNot { it.password in held }.forEach {
                endKey(if (it.password == joined?.password) joined else it)
            }
        }
        if (keys.isNotEmpty()) {
            // Post past the form's current turn so Cancel retires together with a successful save.
            if (outcome is AccountConnectOutcome.Connected) afterwards.launch(Dispatchers.Main) { endUnusedKeys() }
            else endUnusedKeys()
        }
    }
}

private fun StoredAccount.request() = AccountConnectionRequest(serverUrl, username, password, allowLocalHttp)

/** Null when what is saved can't be read: then nothing is known to be nobody's. */
internal fun heldKeys(store: AccountCredentialStore): Set<String>? = try {
    val saved = store.savedAccounts()
    // An account that can't be read just now is left out of the list.
    if (saved.size != store.savedAccountIds().size) null
    else (saved + listOfNotNull(store.load())).filter { it.holdsDeviceKey }.map { it.password }.toSet()
} catch (_: CredentialStoreException) {
    null
}

private suspend fun connectAndSave(
    request: AccountConnectionRequest,
    connect: suspend (AccountConnectionRequest) -> AccountConnectionResult,
    store: AccountCredentialStore,
    stillWanted: () -> Boolean,
    replacement: AccountReplacement?,
    checkLibrary: suspend (StoredAccount, AccountConnectionRequest, String) -> DomainError?,
    previousActive: StoredAccount?,
    savedAccounts: List<StoredAccount>,
): AccountConnectOutcome {
    val result = connect(request)
    // Checked after the connector returns and before anything is saved: an attempt the user
    // cancelled or replaced must never leave credentials behind, even when the server accepted them.
    if (!stillWanted()) return AccountConnectOutcome.Superseded
    return when (result) {
        is AccountConnectionResult.Failed -> AccountConnectOutcome.Failed(result.error, result.plainHttpAddress)
        is AccountConnectionResult.Connected -> {
            val serverName = result.account.serverType.ifBlank {
                runCatching { URI(result.account.normalizedBaseUrl).host }
                    .getOrNull()
                    .orEmpty()
                    .ifBlank { result.account.normalizedBaseUrl }
            }
            try {
                val username = result.account.canonicalUsername ?: request.username
                val password = result.account.passwordPrefix + request.password
                val identity = com.legitimateapps.dulcet.core.MediaBindingIdentity
                val policy = com.legitimateapps.dulcet.core.SavedServerPolicy
                val previous = savedAccounts.firstOrNull {
                    identity.canonicalServerUrl(it.serverUrl) == identity.canonicalServerUrl(result.account.normalizedBaseUrl) &&
                        (it.username == username || (it == previousActive && it.username == request.username && it.password == request.password))
                }
                if (store.onStorage { store.load() } != previousActive) return AccountConnectOutcome.Superseded
                var previousIdentity = store.onStorage { previous?.let(store::acceptedServerIdentity).orEmpty() }
                if (previous != null && policy.mayHoldTheSameLibrary(previousIdentity, result.account.serverIdentity)) {
                    val error = store.onStorage {
                        checkLibrary(previous, request.copy(serverUrl = previous.serverUrl, username = username, password = password), result.account.serverIdentity)
                    }
                    if (!stillWanted()) return AccountConnectOutcome.Superseded
                    if (error == null) previousIdentity = result.account.serverIdentity
                    else if (error != DomainError.Protocol.ServerIdentityChanged) return AccountConnectOutcome.Failed(error)
                }
                val confirmsSaved = previous != null && policy.canContinue(previous.serverUrl, previous.username,
                    previousIdentity, result.account.normalizedBaseUrl, username, result.account.serverIdentity)
                // Exact saved credentials can also learn a canonical spelling from getUser. An
                // unrelated typed spelling only continues when the server confirms the saved name.
                val learnsCanonical = previous != null && previous.username == request.username &&
                    previous.password == request.password && !policy.isServerReplacement(previousIdentity, result.account.serverIdentity)
                val continuesSaved = confirmsSaved || learnsCanonical
                val confirmed = StoredAccount(previous?.id.orEmpty(), serverName, result.account.normalizedBaseUrl,
                    username, password, request.allowLocalHttp, result.account.serverIdentity)
                if (previous != null && !continuesSaved) {
                    if (replacement == null || !replacement.confirmAndRemove(previous, stillWanted)) {
                        com.legitimateapps.dulcet.core.AndroidServerIdentity.libraryQuestionAnswered(previous.id)
                        return AccountConnectOutcome.Superseded
                    }
                }
                if (!stillWanted()) return AccountConnectOutcome.Superseded
                val changesSelection = previous?.id != previousActive?.id || !continuesSaved
                if (previousActive != null && changesSelection && (previous == null || continuesSaved) && replacement?.retirePlayback() == false)
                    return AccountConnectOutcome.PersistenceFailed
                if (!stillWanted()) return AccountConnectOutcome.Superseded
                val enroll = 1 in result.account.capabilities.extensions["dulcetRoutes"].orEmpty() &&
                    confirmed.serverUrl.startsWith("https://")
                val attempt = currentCoroutineContext().job
                // Cancellation can withdraw a queued save. Once committed, deliver its result even
                // if Cancel arrived during the write or on the way back to the form.
                val saved = withContext(NonCancellable) {
                    store.onStorage {
                        if (!attempt.isActive) return@onStorage null
                        if ((previous == null || continuesSaved || previous != previousActive) &&
                            store.load() != previousActive) return@onStorage null
                        val continued = if (continuesSaved)
                            store.saveAuthenticatedContinuation(requireNotNull(previous), confirmed, enroll) else null
                        val kept = if (continued == null) store.saveAdditional(confirmed, enroll)
                        else {
                            if (continued.id != store.activeAccountId() && store.activate(continued.id) == null)
                                throw CredentialStoreException(CredentialStoreException.Reason.PersistenceFailed)
                            continued
                        }
                        if (store is AndroidAccountCredentialStore) result.account.downloadRole?.let { store.rememberDownloadAccess(kept.id, it) }
                        kept
                    }
                } ?: return AccountConnectOutcome.Superseded
                SavedAccountConnection.connectedOnTheForm(saved.id)
                if (continuesSaved && store is AndroidAccountCredentialStore) {
                    afterwards.launch(Dispatchers.IO) { runCatching { store.resumeDownloads(saved.id) } }
                }
                if (enroll) AccountEnrollment.start(store, saved.id, request.copy(password = password))
                AccountConnectOutcome.Connected(serverName, result.account.normalizedBaseUrl)
            } catch (_: CredentialStoreException) {
                AccountConnectOutcome.PersistenceFailed
            }
        }
    }
}
