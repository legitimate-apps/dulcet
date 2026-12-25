package com.legitimateapps.dulcet.join

import com.legitimateapps.dulcet.AccountCredentialStore
import com.legitimateapps.dulcet.StoredAccount
import com.legitimateapps.dulcet.core.AccountConnectionRequest
import com.legitimateapps.dulcet.core.AccountConnectionResult
import com.legitimateapps.dulcet.core.DomainError
import com.legitimateapps.dulcet.core.ServerIdentityPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Signing in again through another device that knows the same server by another address: the music here must not seem gone. */
class JoinBesideSavedTest {
    private val key = "dulcet_dk_" + "a".repeat(36) + "." + "k".repeat(43) + "@home"

    private fun saved(id: String, url: String, server: String = "home", username: String = "sam") =
        StoredAccount(id, "Music", url, username, "an old key", url.startsWith("http://"), ServerIdentityPolicy.identity("dulcet", server))

    /** The address signed in to, and the one the music stays at. */
    private fun arriving(url: String, vararg here: StoredAccount, getsIn: Boolean = true): Pair<String, String?> = runBlocking {
        val store = object : AccountCredentialStore {
            override fun load() = here.firstOrNull()

            override fun savedAccounts() = here.toList()

            override fun save(serverName: String, serverUrl: String, username: String, password: String, allowLocalHttp: Boolean) = error("Only read")

            override fun delete() = error("Only read")
        }
        val arrival = JoinArrival.SignedIn(AccountConnectionRequest(url, "sam", key, url.startsWith("http://"))).besideSaved(store) { getsIn }
        val signedIn = assertIs<JoinArrival.SignedIn>(arrival)
        assertEquals(key, signedIn.request.password)
        assertEquals(signedIn.request.serverUrl.startsWith("http://"), signedIn.request.allowLocalHttp)
        signedIn.request.serverUrl to signedIn.staysAt
    }

    @Test fun theSameServerKeepsItsSavedAddress() {
        val away = "https://music.example.com"
        val home = "https://music.home.example"
        assertEquals(away to null, arriving(home, saved("1", away)))
        assertEquals(away to null, arriving("http://192.0.2.5:4533", saved("1", away)))
        assertEquals("http://192.0.2.5:4533" to null, arriving("http://192.0.2.6:4533", saved("1", "http://192.0.2.5:4533")))
        assertEquals(home to null, arriving(home, saved("1", away), saved("2", home)), "That very address is saved too")
    }

    @Test fun aSavedAddressThatIsGoneLocksNobodyOut() {
        val away = "https://music.example.com"
        val home = "https://music.home.example"
        assertEquals(home to away, arriving(home, saved("1", away), getsIn = false))
    }

    @Test fun aBusyServerIsNotGone() {
        assertTrue(AccountConnectionResult.Failed(DomainError.Server.Busy(null)).getsIn)
        // The server just answered at the new address, so a gateway that can't reach it leads nowhere.
        assertFalse(AccountConnectionResult.Failed(DomainError.Server.HttpStatus(502)).getsIn)
        assertFalse(AccountConnectionResult.Failed(DomainError.Transport.Unreachable).getsIn)
    }

    @Test fun aKeyThatCameOverHttpsStaysOffAPlainAddress() {
        assertEquals("https://music.example.com" to "http://192.0.2.5:4533",
            arriving("https://music.example.com", saved("1", "http://192.0.2.5:4533")))
    }

    @Test fun anotherServerOrPersonIsAnotherAccount() {
        val new = "https://music.example.com"
        assertEquals(new to null, arriving(new))
        assertEquals(new to null, arriving(new, saved("1", "https://other.example.com", server = "elsewhere")))
        assertEquals(new to null, arriving(new, saved("1", "https://other.example.com", server = "")))
        assertEquals(new to null, arriving(new, saved("1", "https://other.example.com", username = "robin")))
    }
}
