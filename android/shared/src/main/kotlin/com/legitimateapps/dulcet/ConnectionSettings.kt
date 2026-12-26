package com.legitimateapps.dulcet

import android.content.Context
import android.content.SharedPreferences
import com.legitimateapps.dulcet.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

public data class ConnectionSettingsState(
    val snapshot: ConnectionSnapshot? = null,
    val canUpgrade: Boolean = false,
    val busy: Boolean = false,
    val error: Boolean = false,
)

internal interface ConnectionSettingsBackend {
    fun observeSelection(changed: () -> Unit): AutoCloseable? = null
    fun account(): StoredAccount?
    fun anchor(account: StoredAccount): OwnershipAnchor
    fun restore(anchor: OwnershipAnchor): ConnectionSnapshot
    suspend fun enroll(request: ConnectionEnrollmentRequest): ConnectionEnrollmentResult
    fun remove(anchor: OwnershipAnchor, routeId: String): ConnectionSnapshot
}

/** A displayed snapshot carries its owner into every mutation and asynchronous publication. */
public class ConnectionSettings internal constructor(
    private val scope: CoroutineScope,
    private val backend: ConnectionSettingsBackend,
    private val storage: CoroutineContext = EmptyCoroutineContext,
) : AutoCloseable {
    public constructor(context: Context, scope: CoroutineScope) : this(scope, object : ConnectionSettingsBackend {
        private val credentials = AndroidAccountCredentialStore(context.applicationContext)
        private val connections = AndroidConnections(context.applicationContext)
        override fun observeSelection(changed: () -> Unit) = connections.observeSelection(scope, changed)
        override fun account() = credentials.load()
        override fun anchor(account: StoredAccount) = OwnershipAnchor(account.id, account.serverUrl,
            account.username, credentials.acceptedServerIdentity(account))
        override fun restore(anchor: OwnershipAnchor) = connections.restore(anchor)
        override suspend fun enroll(request: ConnectionEnrollmentRequest) = connections.enroll(request).also {
            if (it is ConnectionEnrollmentResult.Enrolled) credentials.enrolled(request.anchor.accountId)
        }
        override fun remove(anchor: OwnershipAnchor, routeId: String) = connections.remove(anchor, routeId)
    }, AndroidPlaybackStorage.accountDispatcher) {
        preferences = context.applicationContext.getSharedPreferences(AndroidAccountCredentialStore.PREFERENCES_NAME, Context.MODE_PRIVATE)
        preferences?.registerOnSharedPreferenceChangeListener(preferenceListener)
    }
    private var preferences: SharedPreferences? = null
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> restore() }
    private val mutable = MutableStateFlow(ConnectionSettingsState())
    public val state = mutable.asStateFlow()
    private var generation = 0L
    @Volatile private var closed = false

    private val selectionObservation = backend.observeSelection {
        if (mutable.value.snapshot != null) restore()
    }

    private fun currentAnchor(): OwnershipAnchor? = backend.account()?.let(backend::anchor)

    public fun restore() {
        scope.launch(storage) { if (!closed) refresh() }
    }

    private fun refresh() {
        try {
            val account = backend.account()
            val owner = account?.let(backend::anchor)
            val snapshot = owner?.let(backend::restore)
            if (closed || owner != currentAnchor()) return
            val sameOwner = owner != null && owner == mutable.value.snapshot?.anchor
            if (!sameOwner) generation++
            mutable.value = ConnectionSettingsState(snapshot, account?.serverUrl?.startsWith("http://") == true,
                busy = sameOwner && mutable.value.busy)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            generation++
            if (!closed) mutable.value = ConnectionSettingsState(error = true)
        }
    }

    public fun enroll(owner: OwnershipAnchor, httpsUrl: String? = null) {
        scope.launch(storage) {
            if (closed || mutable.value.busy) return@launch
            val operation = ++generation
            try {
                val account = backend.account()
                if (account == null || backend.anchor(account) != owner || mutable.value.snapshot?.anchor != owner)
                    return@launch refresh()
                mutable.value = mutable.value.copy(busy = true, error = false)
                val snapshot = backend.restore(owner)
                val bootstrap = httpsUrl ?: if (snapshot.enrolled) ConnectionEnrollmentSources.verification(snapshot)
                    else account.serverUrl
                val result = bootstrap?.let {
                    backend.enroll(ConnectionEnrollmentRequest(owner,
                        AccountConnectionRequest(it, account.username, account.password, false), explicitAdd = httpsUrl != null))
                }
                if (closed || operation != generation) return@launch
                if (currentAnchor() != owner) return@launch refresh()
                mutable.value = if (result is ConnectionEnrollmentResult.Enrolled)
                    ConnectionSettingsState(result.snapshot, account.serverUrl.startsWith("http://"))
                else mutable.value.copy(busy = false, error = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                if (!closed && operation == generation) {
                    refresh()
                    if (operation == generation) mutable.value = mutable.value.copy(busy = false, error = true)
                }
            } finally { if (!closed && operation == generation) mutable.value = mutable.value.copy(busy = false) }
        }
    }

    public fun remove(owner: OwnershipAnchor, routeId: String) {
        scope.launch(storage) {
            if (closed || mutable.value.busy) return@launch
            try {
                if (currentAnchor() == owner && mutable.value.snapshot?.anchor == owner) backend.remove(owner, routeId)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Reload what is still saved. */ }
            if (!closed) refresh()
        }
    }

    override fun close() {
        closed = true
        selectionObservation?.close()
        preferences?.unregisterOnSharedPreferenceChangeListener(preferenceListener)
        preferences = null
    }
}
