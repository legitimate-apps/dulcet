package com.legitimateapps.dulcet.core

import com.legitimateapps.dulcet.database.DulcetDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

/** Origin-authenticated server lineage, not a software release or a server-supplied display name. */
public object ServerIdentityPolicy {
    public fun identity(serverType: String, instanceId: String = ""): String = JsonArray(listOf(
        JsonPrimitive(serverType.trim().lowercase()), JsonPrimitive(instanceId),
    )).toString()

    /** A legacy credential without an identity learns it on its first successful negotiation. */
    public fun isReplacement(previous: String, current: String): Boolean {
        if (previous.isEmpty()) return false
        val old = decode(previous) ?: return true
        val new = decode(current) ?: return true
        // An older client knew only the implementation. Learning its advertised lineage is safe;
        // losing a previously known lineage is not permission to reuse its identifiers.
        return (old.first.isNotEmpty() && old.first != new.first) || (old.second.isNotEmpty() && old.second != new.second)
    }

    /** The same kind of server under another instance: a restore, or another library. Its songs tell. */
    internal fun mayHoldTheSameLibrary(previous: String, current: String): Boolean {
        val old = decode(previous) ?: return false
        val new = decode(current) ?: return false
        return old.first == new.first && old.second.isNotEmpty() && new.second.isNotEmpty() && old.second != new.second
    }

    internal fun requiresDiscovery(previous: String, serverType: String): Boolean =
        decode(previous)?.let { it.first == serverType.trim().lowercase() && it.second.isNotEmpty() } == true

    internal fun isDulcetServer(identity: String): Boolean = decode(identity)?.first in DULCET_SERVER_TYPES

    private fun decode(value: String): Pair<String, String>? = try {
        val parts = Json.parseToJsonElement(value).jsonArray
        if (parts.size != 2 || parts.any { !it.jsonPrimitive.isString }) null
        else parts[0].jsonPrimitive.content to parts[1].jsonPrimitive.content
    } catch (_: Exception) { null }
}

/** The selection rule is shared by every shell. Authentication, not typed case, names a user. */
public object SavedServerPolicy {
    public fun samePrincipal(savedUrl: String, savedUsername: String,
        connectedUrl: String, confirmedUsername: String): Boolean =
        savedUsername == confirmedUsername && savedServerEndpointMatches(savedUrl, connectedUrl)

    // A different address must prove its instance before authentication. Only plain routes do that.
    public fun canSendSavedPassword(savedUrl: String, address: String, identity: String): Boolean =
        savedUrl == address || savedServerEndpointMatches(savedUrl, address) ||
            (isPlain(address) && ConnectionEnrollmentStore.lineage(identity).isNotBlank())

    public fun isServerReplacement(savedServerIdentity: String, connectedServerIdentity: String): Boolean =
        ServerIdentityPolicy.isReplacement(savedServerIdentity, connectedServerIdentity)

    /** Whether its songs can decide before the person is asked: the same kind of server, another instance. */
    public fun mayHoldTheSameLibrary(savedServerIdentity: String, connectedServerIdentity: String): Boolean =
        ServerIdentityPolicy.mayHoldTheSameLibrary(savedServerIdentity, connectedServerIdentity)

    public fun canContinue(savedUrl: String, savedUsername: String, savedServerIdentity: String,
        connectedUrl: String, confirmedUsername: String, connectedServerIdentity: String): Boolean =
        samePrincipal(savedUrl, savedUsername, connectedUrl, confirmedUsername) &&
            !isServerReplacement(savedServerIdentity, connectedServerIdentity)

    /**
     * Where an account goes that another device handed over with this device's own [deviceKey], beside one that is saved here. The same
     * person at the same server may be saved under another address: it stays that account then, with its music. But a key that came
     * over https never goes to a plain address.
     */
    public fun joinedAddress(savedUrl: String, savedUsername: String, savedServerIdentity: String,
        joinedUrl: String, username: String, deviceKey: String): JoinedAddress {
        val instance = DeviceKey.of(deviceKey)?.instanceId
        return when {
            savedUsername != username -> JoinedAddress.Another
            savedServerEndpointMatches(savedUrl, joinedUrl) -> JoinedAddress.Same
            // Without a key nothing says yet which server that is.
            instance == null || !ServerIdentityPolicy.isDulcetServer(savedServerIdentity) || ConnectionEnrollmentStore.lineage(savedServerIdentity) != instance ->
                JoinedAddress.Another
            isPlain(savedUrl) && !isPlain(joinedUrl) -> JoinedAddress.SavedIsPlain
            else -> JoinedAddress.Saved
        }
    }

    private fun isPlain(url: String) = url.trim().startsWith("http://", ignoreCase = true)
}

/** [SavedServerPolicy.joinedAddress]: what is saved here is somebody or something else, the very same, or the same under another address. */
public enum class JoinedAddress { Another, Same, Saved, SavedIsPlain }

/** The envelope `type` Dulcet Server answers with, lowercased as an identity holds it. */
internal val DULCET_SERVER_TYPES = setOf("dulcet", "dulcet server")

internal const val SERVER_IDENTITY_CATEGORY = "account.serverIdentity"
internal const val SERVER_IDENTITY_KEY = "accepted"

/** Written by accepted account negotiation and by [ServerIdentityGate]; a reader alone never adopts a swap. */
internal class ServerIdentityStore(private val database: DulcetDatabase) {
    fun read(serverId: String): String = database.libraryDepthQueries
        .selectEntry(serverId, SERVER_IDENTITY_CATEGORY, SERVER_IDENTITY_KEY).executeAsOneOrNull().orEmpty()

    fun accept(serverId: String, identity: String) {
        require(serverId.isNotBlank() && identity.isNotEmpty())
        database.libraryDepthQueries.putEntry(serverId, SERVER_IDENTITY_CATEGORY, SERVER_IDENTITY_KEY, identity, 0)
    }
}

/**
 * Runs before ANY reconnect outbox or epoch read. A server that answers as another instance is
 * accepted here only when this device's songs show the same library ([SameLibraryCheck]); every
 * path that sends stored ids passes this gate, so each goes on by itself afterwards. Otherwise
 * nothing is deleted, no credential changes and no alias is adopted.
 */
internal class ServerIdentityGate(
    private val database: DulcetDatabase,
    private val serverId: String,
    private val request: AccountConnectionRequest,
    /**
     * Who must answer. A saved sign-in looks for the server this device knows; after a password the person typed it is the one that has
     * just let them in, and what is kept here is compared with that one.
     */
    private val signedInTo: String? = null,
    /** The test seam for the song lookups, beside [connect]. */
    private val askSongs: (suspend (List<String>) -> HeldSongResult)? = null,
    private val connect: (suspend (AccountConnectionRequest) -> AccountConnectionResult)? = null,
) {
    private val store = ServerIdentityStore(database)

    suspend fun validate(): DomainError? {
        val previous = store.read(serverId)
        KnownServers.shared.know(request.serverUrl, request.username, previous)
        val result = connect?.invoke(request) ?: AccountConnector().identify(request, signedInTo ?: previous)
        if (result is AccountConnectionResult.Failed) return result.error
        val answered = (result as AccountConnectionResult.Connected).account.serverIdentity
        val error = database.transactionWithResult {
            val current = store.read(serverId)
            if (current != previous) {
                // Another negotiation accepted lineage, or account removal erased it, while
                // this probe was suspended. Never restore its captured identity over that write.
                if (current == answered) null else DomainError.Transport.Cancelled
            } else if (ServerIdentityPolicy.isReplacement(previous, answered)) {
                DomainError.Protocol.ServerIdentityChanged
            } else {
                // A legacy namespace learns identity only after authenticating the account.
                store.accept(serverId, answered)
                null
            }
        }
        val outcome = if (error == DomainError.Protocol.ServerIdentityChanged &&
            ServerIdentityPolicy.mayHoldTheSameLibrary(previous, answered)
        ) songCheck.withLock { continueOnTheSameLibrary(previous, answered) } else error
        if (outcome == null) {
            ConnectionEnrollmentStore(database).followAcceptedIdentity(serverId, answered)
            KnownServers.shared.know(request.serverUrl, request.username, answered)
        }
        return outcome
    }

    private suspend fun continueOnTheSameLibrary(previous: String, answered: String): DomainError? {
        val current = store.read(serverId)
        // Several paths meet a change at once; the first one's answer serves the rest.
        if (current != previous) return if (current == answered) null else DomainError.Transport.Cancelled
        if (OtherLibraries.holds(serverId, previous, answered)) return DomainError.Protocol.ServerIdentityChanged
        val held = SameLibraryCheck.sample(database, serverId)
        val holdsNothing = held.isEmpty() && dependsOnIds() == 0L
        if (!holdsNothing) {
            val answers = if (held.isEmpty()) emptyMap() else {
                val ids = held.map { it.rawId }
                when (val result = askSongs?.invoke(ids) ?: AccountConnector().heldSongs(request, answered, ids)) {
                    is HeldSongResult.Failed -> return result.error
                    is HeldSongResult.Answered ->
                        if (result.answers.serverIdentity == answered) result.answers.songs else return DomainError.Transport.Cancelled
                }
            }
            if (!SameLibraryCheck.isSame(held, answers)) {
                OtherLibraries.note(serverId, previous, answered)
                return DomainError.Protocol.ServerIdentityChanged
            }
        }
        return database.transactionWithResult {
            if (store.read(serverId) != previous || holdsNothing && dependsOnIds() != 0L) DomainError.Transport.Cancelled
            else {
                if (holdsNothing) forgetSeenLibrary() else restartReads()
                database.connectionsQueries.followIdentity(new_identity = answered, server_id = serverId, old_identity = previous)
                store.accept(serverId, answered)
                null
            }
        }
    }

    /** What would be lost, or go to the wrong song, if the ids meant something else. */
    private fun dependsOnIds(): Long = database.serverDataQueries.countRowsDependingOnIds(serverId).executeAsOne().sum ?: 0L

    /**
     * Rows stay as the device knows them; only what says "current" goes, so the next connection
     * reads every list again even when the restored server names the same last scan.
     */
    private fun restartReads() {
        database.serverDataQueries.forgetReadEpochs(serverId)
        val library = database.myLibraryQueries
        library.selectState(serverId).executeAsOneOrNull()?.let { state ->
            library.updateRead(libraryClockOfAnEarlierServer(state.library_clock), state.complete, state.read_issue_seq,
                state.read_at_wall, serverId)
        }
        database.libraryQueries.selectCheckpoint(serverId).executeAsOneOrNull()?.let {
            LibrarySyncRepository.restartGeneration(database, serverId, it.generation)
        }
    }

    /** No songs to compare and nothing kept: what was browsed may name other things here. */
    private fun forgetSeenLibrary() {
        val binding = database.seenCacheQueries.selectBinding(serverId).executeAsOneOrNull()
        restartReads()
        database.serverDataQueries.deleteSeenCacheForServer(serverId)
        binding?.let { database.seenCacheQueries.insertBinding(serverId, it.normalized_base_url, it.username, 0) }
    }

    private companion object {
        val songCheck = Mutex()
    }
}
