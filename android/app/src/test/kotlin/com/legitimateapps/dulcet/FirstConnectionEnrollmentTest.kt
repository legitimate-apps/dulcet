package com.legitimateapps.dulcet

import android.database.sqlite.SQLiteDatabase
import com.legitimateapps.dulcet.core.*
import com.legitimateapps.dulcet.search.conformance.HostCredentialCipher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.*

/** Real secure-record composition and real Android SQLite; no preseeded media binding or network. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FirstConnectionEnrollmentTest {
    private val context = RuntimeEnvironment.getApplication()
    private val cipher = HostCredentialCipher()
    private val credentials = AndroidAccountCredentialStore(context, object : AccountCredentialCipher {
        override fun encrypt(id: String, plaintext: ByteArray) = cipher.encrypt(id, plaintext)
        override fun decrypt(id: String, payload: ByteArray) = cipher.decrypt(id, payload)
        override fun delete(id: String) = cipher.delete(id)
    })

    @After fun cleanup() {
        credentials.savedAccountIds().forEach { credentials.remove(it) }
        context.getSharedPreferences(AndroidAccountCredentialStore.PREFERENCES_NAME, 0).edit().clear().commit()
    }

    @Test fun firstSignInInitializesAnchoredOwnershipBeforeAutomaticDirectoryEnrollment() = runBlocking {
        assertNull(credentials.load())
        val request = AccountConnectionRequest("https://localhost:9/music", "listener", "synthetic", false)
        val identity = ServerIdentityPolicy.identity("dulcet", "first-sign-in-fixture")
        val observed = CompletableDeferred<Unit>()
        val stopped = CompletableDeferred<Unit>()
        var calls = 0
        var observedEpoch: String? = null
        var observedSaved: StoredAccount? = null
        var observedIdentity: String? = null
        var observedRows = 0
        val store = object : AccountCredentialStore by credentials {
            override suspend fun enrollConnections(account: StoredAccount, request: AccountConnectionRequest) {
                calls++
                observedSaved = credentials.load()
                observedIdentity = credentials.acceptedServerIdentity(account)
                SQLiteDatabase.openDatabase(context.getDatabasePath("dulcet.db").path, null, SQLiteDatabase.OPEN_READONLY).use { database ->
                    database.rawQuery("SELECT value FROM library_depth_entry WHERE server_id=? AND category='download.mediaBinding' AND raw_id='binding'",
                        arrayOf(account.id)).use { rows ->
                        while (rows.moveToNext()) { observedRows++; observedEpoch = rows.getString(0) }
                    }
                }
                observed.complete(Unit)
                try { awaitCancellation() } finally { stopped.complete(Unit) }
            }
        }
        val result = withTimeout(5_000) { connectAndSaveAccount(request, { AccountConnectionResult.Connected(ConnectedAccount(
            request.serverUrl, false, "1.16.1", true, "dulcet", "fixture",
            CapabilitySet(mapOf("dulcetRoutes" to setOf(1)), UserPermissions(true, true, false, false, false), false), emptyList(),
            request.username, identity)) }, store) }
        assertIs<AccountConnectOutcome.Connected>(result)
        withTimeout(5_000) { observed.await() }
        assertEquals(1, calls, "The actual sign-in composition reaches automatic enrollment without a media controller")
        val saved = assertNotNull(credentials.load())
        assertEquals(saved, observedSaved)
        assertEquals(identity, observedIdentity)
        assertEquals("https://localhost:9/music", saved.serverUrl)
        assertEquals(1, observedRows, "Fresh save must establish one real media epoch before automatic enrollment")
        val epoch = assertNotNull(observedEpoch)
        assertTrue(epoch.contains(saved.serverUrl))
        assertTrue(epoch.contains(saved.username))
        credentials.remove(saved.id)
        withTimeout(5_000) { stopped.await() }
    }
}
