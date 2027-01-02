package com.legitimateapps.dulcet

import android.content.Context
import com.legitimateapps.dulcet.core.AndroidAccountData
import com.legitimateapps.dulcet.downloads.AndroidDownloads
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A requested, authenticated replacement; no state changes before the person confirms. */
public data class AccountReplacementOffer(val serverName: String, val downloadCount: Int, val warning: SignOutState? = null)

public interface AccountReplacement {
    public suspend fun retirePlayback(): Boolean = true
    public suspend fun confirmAndRemove(account: StoredAccount, stillWanted: () -> Boolean): Boolean
}

/** Shared by both Android shells. The offer counts stored downloads without opening media. */
public class AndroidAccountReplacement(
    context: Context,
    private val credentials: AccountCredentialStore,
    private val playback: PlaybackRelease = ServicePlaybackRelease(context),
    private val data: AccountDataGateway = CoreAccountDataGateway(context),
    private val countDownloads: suspend (String) -> Int = { AndroidAccountData.downloadedTrackCount(context, it) },
) : AccountReplacement {
    private val mutableOffer = MutableStateFlow<AccountReplacementOffer?>(null)
    public val offer = mutableOffer.asStateFlow()
    private var answer: CompletableDeferred<Boolean>? = null
    private val journal = AccountRemovalJournal(context)

    public fun answer(confirmed: Boolean) {
        if (mutableOffer.value?.warning == null) answer?.complete(confirmed)
    }

    // The address now belongs to a different library. Never send the old library's edits there.
    public fun callbacks(offer: AccountReplacementOffer): SignOutCallbacks {
        fun reply(confirmed: Boolean) { if (mutableOffer.value === offer) answer?.complete(confirmed) }
        return SignOutCallbacks(null, { reply(true) }, { reply(true) }, { reply(false) }, {}, {}, offer.serverName)
    }

    private suspend fun ask(offer: AccountReplacementOffer): Boolean {
        val pending = CompletableDeferred<Boolean>()
        answer = pending
        mutableOffer.value = offer
        return try { pending.await() } finally {
            if (answer === pending) { mutableOffer.value = null; answer = null }
        }
    }
    override suspend fun retirePlayback(): Boolean = playback.release()

    override suspend fun confirmAndRemove(account: StoredAccount, stillWanted: () -> Boolean): Boolean {
        val count = try { countDownloads(account.id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { throw CredentialStoreException(CredentialStoreException.Reason.PersistenceFailed, failure) }
        val offer = AccountReplacementOffer(account.serverName, count)
        if (!ask(offer) || !stillWanted()) return false
        return AndroidAccountData.duringRemoval(account.id) {
            removeConfirmed(account, offer, stillWanted)
        } ?: false
    }

    private suspend fun removeConfirmed(account: StoredAccount, offer: AccountReplacementOffer, stillWanted: () -> Boolean): Boolean {
        suspend fun warn(pending: PendingChanges?, released: Boolean): Boolean {
            val warning = when {
                pending == null -> SignOutState.Unknown(released)
                pending.total == 0L -> return true
                else -> SignOutState.Offer(pending, afterSend = false, hidesAccount = released)
            }
            return ask(offer.copy(warning = warning))
        }
        var seen = readPendingChanges { data.pendingChanges(account) }
        if (!warn(seen, false)) return false
        while (stillWanted()) {
            if (!playback.release()) throw CredentialStoreException(CredentialStoreException.Reason.PersistenceFailed)
            val now = readPendingChanges { data.pendingChanges(account) }
            val covered = if (now == null) seen == null else seen != null && !now.exceeds(seen)
            if (covered) break
            if (!warn(now, true)) return false
            seen = now
        }
        if (!stillWanted()) return false
        val removed = credentials.onStorage {
            if (account !in credentials.savedAccounts()) return@onStorage false
            if (!journal.begin(account.id)) throw CredentialStoreException(CredentialStoreException.Reason.PersistenceFailed)
            if (!journal.keyLeft(account.id)) {
                journal.end(account.id)
                throw CredentialStoreException(CredentialStoreException.Reason.PersistenceFailed)
            }
            try {
                credentials.remove(account.id)
                journal.keyDeleted(account.id)
            } catch (failure: CredentialStoreException) {
                if (failure.reason != CredentialStoreException.Reason.SecureStorageUnavailable) {
                    journal.end(account.id)
                    journal.keyDeleted(account.id)
                    throw failure
                }
                // The encrypted record is gone; keep its failed key deletion for the launch retry.
            }
            true
        }
        if (!removed) return false
        // A failed removal retains its journal. The new namespace can never read the old rows.
        try { data.removeAccountData(account.id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { throw CredentialStoreException(CredentialStoreException.Reason.PersistenceFailed, failure) }
        credentials.onStorage { journal.end(account.id) }
        return true
    }
}

/** Selection keeps every server's persisted state. Only its installed OS playback is retired. */
public suspend fun selectSavedServer(id: String, store: AccountCredentialStore, playback: PlaybackRelease): Boolean {
    return try {
        val previous = store.activeAccountId()
        if (id == previous) return true
        val version = (store as? AndroidAccountCredentialStore)?.version(id)
        if (!store.onStorage { id in store.savedAccountIds() } || !playback.release()) return false
        store.onStorage {
            if (previous != store.activeAccountId() || version != (store as? AndroidAccountCredentialStore)?.version(id) ||
                AndroidAccountData.removalInProgress(id)) return@onStorage false
            com.legitimateapps.dulcet.core.AndroidServerIdentity.requireValidation(id)
            store.activate(id) != null
        }
    } catch (_: CredentialStoreException) { false }
}
