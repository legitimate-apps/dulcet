package com.legitimateapps.dulcet

import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.search.conformance.HostCredentialCipher
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import kotlin.test.*

@RunWith(RobolectricTestRunner::class)
class SavedServerAccountsTest {
    private val context = RuntimeEnvironment.getApplication()
    private val hostCipher = HostCredentialCipher()
    private val cipher = object : AccountCredentialCipher {
        override fun encrypt(id: String, plaintext: ByteArray) = hostCipher.encrypt(id, plaintext)
        override fun decrypt(id: String, payload: ByteArray) = hostCipher.decrypt(id, payload)
        override fun delete(id: String) = hostCipher.delete(id)
    }
    private val store = AndroidAccountCredentialStore(context, cipher)
    @Before fun before() { context.getSharedPreferences(AndroidAccountCredentialStore.PREFERENCES_NAME, 0).edit().clear().commit() }
    @After fun after() {
        store.savedAccountIds().forEach { store.remove(it) }
        context.getSharedPreferences(AccountRemovalJournal.PREFERENCES_NAME, 0).edit().clear().commit()
    }

    @Test fun twoEncryptedServersSurviveRelaunchAndSelectionRetiresPlaybackBeforeActivation() = runBlocking {
        val a = store.saveAdditional(record("https://a.invalid", "alice"))
        val b = store.saveAdditional(record("https://b.invalid", "bob"))
        val relaunched = AndroidAccountCredentialStore(context, cipher)
        assertEquals(setOf(a.id, b.id), relaunched.savedAccountIds())
        assertEquals(b, relaunched.load())
        var releases = 0
        assertTrue(selectSavedServer(a.id, relaunched, PlaybackRelease {
            assertEquals(b.id, relaunched.activeAccountId()); releases++; true
        }))
        assertEquals(a, relaunched.load())
        assertEquals(1, releases)
        assertFalse(selectSavedServer(b.id, relaunched, PlaybackRelease { false }))
        assertEquals(a, relaunched.load(), "Failure to retire playback cannot switch accounts")
        assertTrue(selectSavedServer(b.id, relaunched, PlaybackRelease { true }))
        assertEquals(b, relaunched.load())
        relaunched.delete()
        assertEquals(setOf(a.id), relaunched.savedAccountIds(), "Removing B never removes A")
        assertEquals(a, relaunched.load(), "Signing out of B restores another saved server")
        assertEquals(a, relaunched.activate(a.id))
    }

    @Test fun typedCaseAndPasswordRefreshContinueWhenServerConfirmsTheSavedPrincipal() = runBlocking {
        val a = store.saveAdditional(record("https://music.invalid", "alice"))
        val request = AccountConnectionRequest(a.serverUrl, "Alice", "new-password", false)
        assertIs<AccountConnectOutcome.Connected>(connectAndSaveAccount(request,
            { connected("alice", "Navidrome", "99.0") }, store))
        assertEquals(a.id, store.load()?.id)
        assertEquals("alice", store.load()?.username)
        assertEquals("new-password", store.load()?.password)
        assertEquals(setOf(a.id), store.savedAccountIds())
    }

    @Test fun navidromeToDulcetSwapRequiresConsentAndRotatesTheNamespace() = swap("Navidrome", "Dulcet Server")
    @Test fun dulcetToNavidromeSwapRequiresConsentAndRotatesTheNamespace() = swap("Dulcet Server", "Navidrome")

    @Test fun aLegacyUnknownRecordCannotForgetTheServerIdentityLearnedByTheReader() = learnedIdentityRequiresConsent(
        savedType = "My music", savedIdentity = "", learnedIdentity = ServerIdentityPolicy.identity("navidrome"),
        connectedType = "dulcet", connectedIdentity = ServerIdentityPolicy.identity("dulcet"))

    @Test fun aProductOnlyRecordCannotForgetTheInstanceIdentityLearnedByTheReader() = learnedIdentityRequiresConsent(
        savedType = "dulcet", savedIdentity = ServerIdentityPolicy.identity("dulcet"),
        learnedIdentity = ServerIdentityPolicy.identity("dulcet", "original-instance"),
        connectedType = "dulcet", connectedIdentity = ServerIdentityPolicy.identity("dulcet", "replacement-instance"))

    private fun learnedIdentityRequiresConsent(savedType: String, savedIdentity: String, learnedIdentity: String,
        connectedType: String, connectedIdentity: String) = runBlocking {
        val original = store.saveAdditional(record("https://music.invalid", "alice").copy(
            serverName = savedType, serverIdentity = savedIdentity))
        // A background authenticated identity check can learn more than a legacy credential knows.
        AndroidServerIdentity.accept(context, original.id, learnedIdentity)
        val log = mutableListOf<String>()
        val data = object : AccountDataGateway {
            override suspend fun pendingChanges(account: StoredAccount): PendingChanges? = null
            override suspend fun send(account: StoredAccount, changes: Boolean): PendingChanges? = null
            override suspend fun removeAccountData(serverId: String) { log += "remove" }
            override suspend fun sweep(activeAccountId: () -> String?): Set<String> = emptySet()
        }
        val replacement = AndroidAccountReplacement(context, store, PlaybackRelease { log += "retire"; true }, data,
            countDownloads = { 8 })
        val accepted = connected("alice", connectedType, "2").let { it.copy(account = it.account.copy(serverIdentity = connectedIdentity)) }
        val pending = async { connectAndSaveAccount(AccountConnectionRequest(original.serverUrl, "alice", original.password, false),
            { accepted }, store, replacement = replacement,
            checkLibrary = { _, _, _ -> com.legitimateapps.dulcet.core.DomainError.Protocol.ServerIdentityChanged }) }
        replacement.offer.first { it != null }
        assertEquals(8, replacement.offer.value?.downloadCount, "Accepted database lineage must survive stale credentials")
        assertEquals(original, store.load(), "Identity lookup must not rewrite the credential or selection")
        replacement.answer(false)
        assertIs<AccountConnectOutcome.Superseded>(pending.await())
        assertEquals(original, store.load())
        assertTrue(log.isEmpty(), "Cancelling preserves playback and every local store")
    }

    @Test fun replacementAsksAboutAPlayRecordedDuringConfirmation() = runBlocking {
        val original = store.saveAdditional(record("https://music.invalid", "alice"))
        var pending = PendingChanges(emptySet(), 0)
        val data = object : AccountDataGateway by CoreAccountDataGateway(context) {
            override suspend fun pendingChanges(account: StoredAccount) = pending
            override suspend fun removeAccountData(serverId: String) = error("Discard was declined")
        }
        val replacement = AndroidAccountReplacement(context, store, PlaybackRelease {
            if (pending.plays.isEmpty()) pending = PendingChanges(setOf("last"), 0)
            true
        }, data) { 0 }
        val attempt = async { replacement.confirmAndRemove(original) { true } }
        yield()
        replacement.answer(true)
        yield()
        val offer = assertNotNull(replacement.offer.value)
        assertEquals(pending, assertIs<SignOutState.Offer>(offer.warning).pending)
        assertTrue(com.legitimateapps.dulcet.core.AndroidAccountData.removalInProgress(original.id))
        pending = PendingChanges(setOf("later"), 0)
        replacement.callbacks(offer).signOut()
        yield()
        val updated = assertNotNull(replacement.offer.value)
        assertEquals(pending, assertIs<SignOutState.Offer>(updated.warning).pending)
        replacement.callbacks(updated).stay()
        assertFalse(attempt.await())
        assertFalse(com.legitimateapps.dulcet.core.AndroidAccountData.removalInProgress(original.id))
        assertEquals(original, store.load())
    }

    private fun swap(oldType: String, newType: String) = runBlocking {
        val original = store.saveAdditional(record("https://music.invalid", "alice").copy(
            serverName = oldType, serverIdentity = ServerIdentityPolicy.identity(oldType)))
        val log = mutableListOf<String>()
        val data = object : AccountDataGateway {
            override suspend fun pendingChanges(account: StoredAccount) = PendingChanges(emptySet(), 0)
            override suspend fun send(account: StoredAccount, changes: Boolean): PendingChanges? = null
            override suspend fun removeAccountData(serverId: String) { log += "remove:$serverId"; assertNull(store.load()) }
            override suspend fun sweep(activeAccountId: () -> String?): Set<String> = emptySet()
        }
        val replacement = AndroidAccountReplacement(context, store, PlaybackRelease { log += "retire"; true }, data,
            countDownloads = { assertEquals(original.id, it); 7 })
        val request = AccountConnectionRequest(original.serverUrl, "alice", original.password, false)
        suspend fun attempt() = connectAndSaveAccount(request, { connected("alice", newType, "1") }, store,
            replacement = replacement)
        val cancelled = async { attempt() }
        replacement.offer.first { it != null }
        assertEquals(7, replacement.offer.value?.downloadCount)
        assertEquals(original, store.load())
        replacement.answer(false)
        assertIs<AccountConnectOutcome.Superseded>(cancelled.await())
        assertEquals(original, store.load())
        assertEquals(emptyList(), log)
        val accepted = async { attempt() }
        replacement.offer.first { it != null }
        replacement.answer(true)
        assertIs<AccountConnectOutcome.Connected>(accepted.await())
        assertEquals(listOf("retire", "remove:${original.id}"), log)
        assertNotEquals(original.id, store.load()?.id)
        assertEquals(1, store.savedAccountIds().size)
    }

    /** A key nobody holds would stand in the list of devices, and work. */
    @Test fun aDeviceKeyThatIsNotKeptOrWasReplacedEnds() = runBlocking {
        val ended = mutableListOf<String>()
        suspend fun attempt(password: String, wanted: () -> Boolean = { true }, result: AccountConnectionResult = connected("alice", "Navidrome", "1")) =
            connectAndSaveAccount(AccountConnectionRequest("https://music.invalid", "alice", password, false), { result }, store,
                stillWanted = wanted, endKey = { ended += it.password })
        attempt("dulcet_dk_1", result = AccountConnectionResult.Failed(com.legitimateapps.dulcet.core.DomainError.Transport.Timeout))
        assertEquals(emptyList(), ended, "The server is only out of reach: the same key is tried again")
        attempt("dulcet_dk_1", wanted = { false })
        attempt("dulcet_dk_2", result = AccountConnectionResult.Failed(com.legitimateapps.dulcet.core.DomainError.Auth.InvalidCredentials))
        assertEquals(listOf("dulcet_dk_1", "dulcet_dk_2"), ended)
        assertIs<AccountConnectOutcome.Connected>(attempt("dulcet_dk_3"))
        assertEquals(2, ended.size, "The one that is kept goes on")
        assertIs<AccountConnectOutcome.Connected>(attempt("dulcet_dk_4"))
        awaitCleanup { ended.size >= 3 }
        assertEquals("dulcet_dk_3", ended.last(), "The next one took its place")
        attempt("a password")
        awaitCleanup { ended.size >= 4 }
        assertEquals(listOf("dulcet_dk_1", "dulcet_dk_2", "dulcet_dk_3", "dulcet_dk_4"), ended)
        val given = AccountConnectionRequest("http://192.0.2.5:4533", "alice", "dulcet_dk_5", true)
        connectAndSaveAccount(AccountConnectionRequest("https://music.invalid", "alice", "dulcet_dk_5", false),
            { AccountConnectionResult.Failed(com.legitimateapps.dulcet.core.DomainError.Protocol.ServerIdentityChanged) }, store,
            joined = given, endKey = { ended += it.serverUrl })
        assertEquals(given.serverUrl, ended.last(), "Another machine stands at the saved address: the key ends where it was given")
    }

    /** An account that can't be read for a moment is still somebody's. */
    @Test fun anAccountThatCannotBeReadKeepsItsKey() = runBlocking {
        val other = store.saveAdditional(record("https://other.invalid", "alice").copy(password = "dulcet_dk_1"))
        var unreadable = false
        val checked = CompletableDeferred<Unit>()
        val flaky = object : AccountCredentialStore by store {
            override fun savedAccounts() = store.savedAccounts().filterNot { unreadable && it.id == other.id }.also {
                if (unreadable) checked.complete(Unit)
            }
        }
        val ended = mutableListOf<String>()
        assertIs<AccountConnectOutcome.Connected>(connectAndSaveAccount(AccountConnectionRequest("https://music.invalid", "alice", "dulcet_dk_2", false),
            { unreadable = true; connected("alice", "Navidrome", "1") }, flaky, endKey = { ended += it.password }))
        awaitCleanup { checked.isCompleted }
        assertEquals(emptyList(), ended)
    }

    private suspend fun awaitCleanup(done: () -> Boolean) {
        withTimeout(5_000) {
            while (!done()) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
                delay(5)
            }
        }
    }

    private fun record(url: String, username: String) = StoredAccount("new", "Navidrome", url, username, "secret", false,
        ServerIdentityPolicy.identity("Navidrome"))
    private fun connected(username: String, type: String, version: String) = AccountConnectionResult.Connected(
        ConnectedAccount("https://music.invalid", false, "1.16.1", true, type, version,
            CapabilitySet(emptyMap(), UserPermissions(true, true, false, false, false), true), emptyList(), username))
}
