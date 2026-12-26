package com.legitimateapps.dulcet

import android.app.Application
import com.legitimateapps.dulcet.shared.R as SharedR
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AccountConnectionResult
import com.legitimateapps.dulcet.core.AccountConnector
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.library.StreamingServicesOwner
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import com.legitimateapps.dulcet.core.AndroidPlaybackStorage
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

internal class AccountConnectViewModel internal constructor(
    application: Application,
    private val gateway: AccountConnectionGateway,
    private val credentialStore: AccountCredentialStore,
    defaults: ChannelDefaults,
    accountData: AccountDataGateway = CoreAccountDataGateway(application),
    private val playbackRelease: PlaybackRelease = ServicePlaybackRelease(application),
    removalJournal: AccountRemovalJournal = AccountRemovalJournal(application),
    private val accountDispatcher: kotlinx.coroutines.CoroutineDispatcher = kotlinx.coroutines.Dispatchers.Main.immediate,
) : AndroidViewModel(application) {
    constructor(application: Application) : this(
        application = application,
        gateway = CoreAccountConnectionGateway(),
        credentialStore = AndroidAccountCredentialStore(application),
        defaults = ActiveChannelDefaults,
        accountDispatcher = AndroidPlaybackStorage.accountDispatcher,
    )

    val streaming = StreamingServicesOwner()

    override fun onCleared() { streaming.close() }

    private val initialServerUrl = defaults.preconfiguredServerUrl.orEmpty()
    private val mutableState = MutableStateFlow(AccountConnectUiState(serverUrl = initialServerUrl))
    val state: StateFlow<AccountConnectUiState> = mutableState.asStateFlow()
    private var connectionJob: Job? = null
    private var connectionGeneration: Long = 0
    val replacement = AndroidAccountReplacement(application, credentialStore, playbackRelease, accountData)
    private val mutableAdding = MutableStateFlow(false)
    val adding = mutableAdding.asStateFlow()

    /** After signing in through another device: the old address of the same server, which keeps what was downloaded. */
    val musicStaysAt = MutableStateFlow<String?>(null)
    private var staysAt: String? = null
    private var joined: AccountConnectionRequest? = null
    /** The account whose saved password stands in the form, until somebody types one. */
    private var restored: StoredAccount? = null
    class Accounts(val active: StoredAccount?, val servers: List<StoredAccount>, val unreadable: Boolean)
    val accounts = MutableStateFlow<Accounts?>(null)
    private var accountRead: Job? = null
    fun addServer() {
        mutableAdding.value = true
        mutableState.value = AccountConnectUiState()
    }

    /** The same page for the account that is open: its address and name stand there, and whoever gets in keeps what is here. */
    fun signInAgain() {
        val saved = accounts.value?.active ?: return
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
        viewModelScope.launch {
            if (!selectSavedServer(id, credentialStore, playbackRelease)) {
                android.widget.Toast.makeText(getApplication<Application>(),
                    if (AndroidPlaybackStorage.lacksSpace.value) SharedR.string.download_not_enough_space
                    else SharedR.string.library_change_not_recorded, android.widget.Toast.LENGTH_LONG).show()
            }
            mutableAdding.value = false
            restoreSavedAccount()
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
        restoreSavedAccount(launching = true)
    }

    /**
     * What another device handed over: [submit] when it holds this device's own key, and otherwise only the password is missing.
     * [staysAt] and [joined] as in [com.legitimateapps.dulcet.join.JoinArrival.SignedIn].
     */
    fun signInWith(request: AccountConnectionRequest, submit: Boolean, staysAt: String? = null, joined: AccountConnectionRequest? = null) {
        // Somebody just said yes to this device; whatever else is being tried here comes second.
        if (mutableState.value.status == AccountConnectStatus.Connecting) submitOrCancel()
        mutableState.value = AccountConnectUiState(request.serverUrl, request.username, request.password, request.allowLocalHttp)
        this.staysAt = staysAt
        this.joined = joined
        if (submit) submitOrCancel()
    }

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
                    else gateway.connectAgain(request, withContext(accountDispatcher) {
                        runCatching { credentialStore.acceptedServerIdentity(untouched) }.getOrDefault(untouched.serverIdentity)
                    })
                },
                credentialStore,
                stillWanted = { submittedGeneration == connectionGeneration },
                replacement = replacement,
                joined = joined,
                endKey = { endKeyLater(getApplication(), it) },
            )
            if (submittedGeneration != connectionGeneration) {
                if (outcome is AccountConnectOutcome.Connected) restoreSavedAccount()
                return@launch
            }
            if (outcome == AccountConnectOutcome.Superseded) {
                mutableState.update { it.copy(status = AccountConnectStatus.Idle) }
                connectionJob = null
                return@launch
            }
            if (outcome is AccountConnectOutcome.Connected) {
                restoreSavedAccount(fillForm = false)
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

    private fun restoreSavedAccount(launching: Boolean = false, fillForm: Boolean = true) {
        accountRead?.cancel()
        accounts.value = null
        accountRead = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            val snapshot = withContext(accountDispatcher) {
                if (launching) {
                    signOut.resumeInterrupted()
                    getApplication<Application>().getSharedPreferences("dulcet.ui", 0).all
                }
                val active = runCatching { credentialStore.load() }
                val servers = if (active.getOrNull() == null) emptyList()
                    else runCatching { credentialStore.savedAccounts() }.getOrDefault(emptyList())
                Accounts(active.getOrNull(), servers, active.exceptionOrNull() is CredentialStoreException)
            }
            val saved = snapshot.active
            if (fillForm && saved != null) {
                restored = saved.takeUnless { it.holdsDeviceKey }
                mutableState.value = AccountConnectUiState(
                    serverUrl = saved.serverUrl,
                    username = saved.username,
                    password = if (saved.holdsDeviceKey) "" else saved.password,
                    allowLocalHttp = saved.allowLocalHttp,
                    status = AccountConnectStatus.Saved(saved.serverName),
                )
            } else if (snapshot.unreadable) mutableState.update { it.copy(status = AccountConnectStatus.Unreadable) }
            accounts.value = snapshot
        }
    }

    /**
     * The signed-out account leaves nothing in the form: the restored password in particular would
     * otherwise stay in memory, and a later Connect would send it again.
     */
    private fun clearAfterSignOut() {
        streaming.close()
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
