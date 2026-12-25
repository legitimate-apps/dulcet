package com.legitimateapps.dulcet

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AccountConnectionResult
import com.legitimateapps.dulcet.core.AccountConnector
import com.legitimateapps.dulcet.core.DomainError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal fun interface AccountConnectionGateway {
    suspend fun connect(request: AccountConnectionRequest): AccountConnectionResult

    /** With the password that was saved, not typed: an address without encryption first says that it is still the server of [savedIdentity]. */
    suspend fun connectAgain(request: AccountConnectionRequest, savedIdentity: String): AccountConnectionResult = connect(request)
}

private class CoreAccountConnectionGateway(
    private val connector: AccountConnector = AccountConnector(),
) : AccountConnectionGateway {
    override suspend fun connect(request: AccountConnectionRequest): AccountConnectionResult =
        connector.connect(request, typed = true)

    override suspend fun connectAgain(request: AccountConnectionRequest, savedIdentity: String): AccountConnectionResult =
        connector.connect(request, savedIdentity)
}

internal sealed interface AccountConnectStatus {
    data object Idle : AccountConnectStatus
    data object Connecting : AccountConnectStatus
    data class Saved(val serverName: String) : AccountConnectStatus
    data class Connected(val serverName: String) : AccountConnectStatus
    data class Failed(val presentation: AccountFailurePresentation) : AccountConnectStatus
    data object PersistenceFailed : AccountConnectStatus
    /** The saved account's record could not be read at launch (its Keystore key lost, say). */
    data object Unreadable : AccountConnectStatus
}


internal data class AccountConnectUiState(
    val serverUrl: String = "",
    val username: String = "",
    val password: String = "",
    val allowLocalHttp: Boolean = false,
    val status: AccountConnectStatus = AccountConnectStatus.Idle,
    /** The typed home server has no HTTPS; whether to go on without is being asked. */
    val plainOffer: String? = null,
) {
    override fun toString(): String =
        "AccountConnectUiState(serverUrl=<redacted>, username=<redacted>, " +
            "password=<redacted>, allowLocalHttp=$allowLocalHttp, status=$status)"
}

internal sealed interface DemoConnectStatus {
    data object Idle : DemoConnectStatus
    data object Running : DemoConnectStatus
    data class Failed(val refusal: DemoMusic.Refusal) : DemoConnectStatus
}

internal class DemoServer(
    val serverUrl: String,
    val allowLocalHttp: Boolean = false,
    val requestGuest: suspend () -> DemoMusic.Guest,
) {
    companion object {
        val Production = DemoServer(DemoMusic.SERVER_URL, allowLocalHttp = false) { DemoMusic.newGuest() }
    }
}

internal class AccountConnectViewModel internal constructor(
    application: Application,
    private val gateway: AccountConnectionGateway,
    private val credentialStore: AccountCredentialStore,
    defaults: ChannelDefaults,
    accountData: AccountDataGateway = CoreAccountDataGateway(application),
    private val playbackRelease: PlaybackRelease = ServicePlaybackRelease(application),
    removalJournal: AccountRemovalJournal = AccountRemovalJournal(application),
    private val demoServer: DemoServer = DemoServer.Production,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application = application,
        gateway = CoreAccountConnectionGateway(),
        credentialStore = AndroidAccountCredentialStore(application),
        defaults = ActiveChannelDefaults,
    )

    private val initialServerUrl = defaults.preconfiguredServerUrl.orEmpty()
    private val mutableState = MutableStateFlow(AccountConnectUiState(serverUrl = initialServerUrl))
    val state: StateFlow<AccountConnectUiState> = mutableState.asStateFlow()
    private val mutableDemo = MutableStateFlow<DemoConnectStatus>(DemoConnectStatus.Idle)
    val demo: StateFlow<DemoConnectStatus> = mutableDemo.asStateFlow()
    private var connectionJob: Job? = null
    private var connectionGeneration: Long = 0
    private var demoJob: Job? = null
    private var demoGeneration: Long = 0
    val replacement = AndroidAccountReplacement(application, credentialStore, playbackRelease, accountData)
    private val mutableAdding = MutableStateFlow(false)
    val adding = mutableAdding.asStateFlow()

    /** After signing in through another device: the old address of the same server, which keeps what was downloaded. */
    val musicStaysAt = MutableStateFlow<String?>(null)
    private var staysAt: String? = null
    private var joined: AccountConnectionRequest? = null
    /** The account whose saved password stands in the form, until somebody types one. */
    private var restored: StoredAccount? = null
    fun savedAccounts(): List<StoredAccount> = runCatching { credentialStore.savedAccounts() }.getOrDefault(emptyList())
    fun addServer() {
        cancelDemo()
        mutableAdding.value = true
        mutableState.value = AccountConnectUiState()
    }

    /** The same page for the account that is open: its address and name stand there, and whoever gets in keeps what is here. */
    fun signInAgain() {
        val saved = runCatching { credentialStore.load() }.getOrNull() ?: return
        if (saved.isDemoGuest) {
            signOut.signOutDiscardingChanges()
            return
        }
        cancelDemo()
        mutableAdding.value = true
        mutableState.value = AccountConnectUiState(saved.serverUrl, saved.username, allowLocalHttp = saved.allowLocalHttp)
    }
    fun cancelAdding() {
        connectionGeneration += 1
        connectionJob?.cancel()
        mutableAdding.value = false
        restoreSavedAccount()
    }
    fun switchServer(id: String) {
        cancelDemo()
        viewModelScope.launch {
            if (selectSavedServer(id, credentialStore, playbackRelease)) {
                mutableAdding.value = false
                restoreSavedAccount()
            }
        }
    }

    /** Signing out and removing the account (spec §14.7). */
    val signOut = AccountSignOut(
        scope = viewModelScope,
        credentials = credentialStore,
        accountData = accountData,
        playback = playbackRelease,
        journal = removalJournal,
        leave = { endOwnKey(application, it) },
        onSignedOut = ::clearAfterSignOut,
    )

    init {
        // Before anything is restored: a credential whose sign-out the previous process began is
        // deleted here, synchronously, so no screen reads it. The rest of that removal, and the sweep
        // of other accounts' data, run in the background (AccountSignOut.resumeInterrupted).
        signOut.resumeInterrupted()
        restoreSavedAccount()
    }

    /**
     * What another device handed over: [submit] when it holds this device's own key, and otherwise only the password is missing.
     * [staysAt] and [joined] as in [com.legitimateapps.dulcet.join.JoinArrival.SignedIn].
     */
    fun signInWith(request: AccountConnectionRequest, submit: Boolean, staysAt: String? = null, joined: AccountConnectionRequest? = null) {
        cancelDemo()
        // Somebody just said yes to this device; whatever else is being tried here comes second.
        if (mutableState.value.status == AccountConnectStatus.Connecting) submitOrCancel()
        mutableState.value = AccountConnectUiState(request.serverUrl, request.username, request.password, request.allowLocalHttp)
        this.staysAt = staysAt
        this.joined = joined
        if (submit) submitOrCancel()
    }

    fun startDemo() {
        if (mutableDemo.value == DemoConnectStatus.Running || !canStartDemo()) return
        demoGeneration += 1
        val generation = demoGeneration
        demoJob?.cancel()
        mutableDemo.value = DemoConnectStatus.Running
        demoJob = viewModelScope.launch {
            val guest = try {
                demoServer.requestGuest()
            } catch (refusal: DemoMusic.Refusal) {
                if (generation == demoGeneration) {
                    mutableDemo.value = DemoConnectStatus.Failed(refusal)
                    demoJob = null
                }
                return@launch
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (generation == demoGeneration) {
                    mutableDemo.value = DemoConnectStatus.Failed(DemoMusic.Refusal.Unreachable)
                    demoJob = null
                }
                return@launch
            }
            if (generation != demoGeneration || !canStartDemo()) {
                if (generation == demoGeneration) {
                    mutableDemo.value = DemoConnectStatus.Idle
                    demoJob = null
                }
                return@launch
            }
            val outcome = connectAndSaveAccount(
                AccountConnectionRequest(
                    serverUrl = demoServer.serverUrl,
                    username = guest.username,
                    password = guest.password,
                    allowLocalHttp = demoServer.allowLocalHttp,
                ),
                gateway::connect,
                credentialStore,
                stillWanted = { generation == demoGeneration && canStartDemo() },
                replacement = replacement,
                endKey = { endKeyLater(getApplication(), it) },
            )
            if (generation != demoGeneration) return@launch
            demoJob = null
            when (outcome) {
                is AccountConnectOutcome.Connected -> {
                    mutableDemo.value = DemoConnectStatus.Idle
                    mutableAdding.value = false
                    // The demo's address and guest name never stand in the form's fields.
                    mutableState.value = AccountConnectUiState(status = AccountConnectStatus.Connected(outcome.serverName))
                }
                AccountConnectOutcome.Superseded -> mutableDemo.value = DemoConnectStatus.Idle
                AccountConnectOutcome.PersistenceFailed, is AccountConnectOutcome.Failed ->
                    mutableDemo.value = DemoConnectStatus.Failed(DemoMusic.Refusal.Unreachable)
            }
        }
    }

    fun cancelDemo() {
        demoGeneration += 1
        demoJob?.cancel()
        demoJob = null
        if (mutableDemo.value != DemoConnectStatus.Idle) mutableDemo.value = DemoConnectStatus.Idle
    }

    private fun canStartDemo(): Boolean =
        !mutableAdding.value &&
            signOut.state.value == SignOutState.Idle &&
            mutableState.value.status.let {
                it == AccountConnectStatus.Idle || it is AccountConnectStatus.Failed || it == AccountConnectStatus.PersistenceFailed
            } &&
            runCatching { credentialStore.activeAccountId() }.getOrNull() == null

    fun updateServerUrl(value: String) = updateFields { copy(serverUrl = value) }
    fun updateUsername(value: String) = updateFields { copy(username = value) }
    fun updatePassword(value: String) = updateFields {
        restored = null
        copy(password = value)
    }
    fun updateAllowLocalHttp(value: Boolean) = updateFields { copy(allowLocalHttp = value) }

    fun answerPlainOffer(connect: Boolean) {
        val address = mutableState.value.plainOffer ?: return
        mutableState.update { it.copy(plainOffer = null) }
        if (!connect) return
        mutableState.update { it.copy(serverUrl = address, allowLocalHttp = true) }
        submitOrCancel()
    }

    fun submitOrCancel() {
        if (mutableState.value.status == AccountConnectStatus.Connecting) {
            connectionGeneration += 1
            connectionJob?.cancel()
            connectionJob = null
            // This device's own key ends with the try that was to keep it.
            mutableState.update { it.copy(status = AccountConnectStatus.Idle, password = if (isDeviceKey(it.password)) "" else it.password) }
            return
        }
        val submitted = mutableState.value
        cancelDemo()
        // Whatever else was changed here: a password nobody typed goes to the server it was saved for.
        val untouched = restored?.takeIf { it.password == submitted.password }
        connectionGeneration += 1
        val submittedGeneration = connectionGeneration
        mutableState.update { it.copy(status = AccountConnectStatus.Connecting) }
        connectionJob = viewModelScope.launch {
            val outcome = connectAndSaveAccount(
                AccountConnectionRequest(
                    serverUrl = submitted.serverUrl,
                    username = submitted.username,
                    password = submitted.password,
                    allowLocalHttp = submitted.allowLocalHttp,
                ),
                { request ->
                    if (untouched == null) gateway.connect(request)
                    else gateway.connectAgain(request, runCatching { credentialStore.acceptedServerIdentity(untouched) }.getOrDefault(untouched.serverIdentity))
                },
                credentialStore,
                stillWanted = { submittedGeneration == connectionGeneration },
                replacement = replacement,
                joined = joined,
                endKey = { endKeyLater(getApplication(), it) },
            )
            if (submittedGeneration != connectionGeneration) return@launch
            if (outcome == AccountConnectOutcome.Superseded) {
                mutableState.update { it.copy(status = AccountConnectStatus.Idle) }
                connectionJob = null
                return@launch
            }
            if (outcome is AccountConnectOutcome.Connected) {
                mutableAdding.value = false
                if (isDeviceKey(submitted.password)) musicStaysAt.value = staysAt
                staysAt = null
                joined = null
            }
            mutableState.update { current ->
                when (outcome) {
                    is AccountConnectOutcome.Connected -> current.copy(
                        serverUrl = outcome.normalizedBaseUrl,
                        status = AccountConnectStatus.Connected(outcome.serverName),
                    )
                    AccountConnectOutcome.PersistenceFailed ->
                        current.copy(status = AccountConnectStatus.PersistenceFailed)
                    is AccountConnectOutcome.Failed -> {
                        // This device's own key: nobody can correct it, so the field is left for a password, unless the server was just out of reach.
                        val hadKey = isDeviceKey(submitted.password)
                        // Another server at the saved address: whoever wants to go there types the password for it.
                        val elsewhere = outcome.error == DomainError.Protocol.ServerIdentityChanged
                        if (outcome.plainHttpAddress != null) current.copy(status = AccountConnectStatus.Idle, plainOffer = outcome.plainHttpAddress)
                        else current.copy(
                            password = if (elsewhere || (hadKey && outcome.error !is DomainError.Transport)) "" else current.password,
                            status = AccountConnectStatus.Failed(outcome.error.signInFailurePresentation(hadKey)),
                        )
                    }
                    AccountConnectOutcome.Superseded -> current
                }
            }
            if (submittedGeneration == connectionGeneration) connectionJob = null
        }
    }

    private fun restoreSavedAccount() {
        try {
            val saved = credentialStore.load() ?: return
            val guest = saved.isDemoGuest
            restored = saved.takeUnless { it.holdsDeviceKey || guest }
            mutableState.value = AccountConnectUiState(
                serverUrl = if (guest) "" else saved.serverUrl,
                username = if (guest) "" else saved.username,
                password = if (saved.holdsDeviceKey || guest) "" else saved.password,
                allowLocalHttp = if (guest) false else saved.allowLocalHttp,
                status = AccountConnectStatus.Saved(saved.serverName),
            )
        } catch (_: CredentialStoreException) {
            mutableState.update { it.copy(status = AccountConnectStatus.Unreadable) }
        }
    }

    /**
     * The signed-out account leaves nothing in the form: the restored password in particular would
     * otherwise stay in memory, and a later Connect would send it again.
     */
    private fun clearAfterSignOut() {
        cancelDemo()
        connectionGeneration += 1
        connectionJob?.cancel()
        connectionJob = null
        mutableAdding.value = false
        mutableState.value = AccountConnectUiState(serverUrl = initialServerUrl)
        restoreSavedAccount()
    }

    private fun updateFields(transform: AccountConnectUiState.() -> AccountConnectUiState) {
        if (mutableState.value.status != AccountConnectStatus.Connecting) {
            mutableState.update(transform)
        }
    }
}
