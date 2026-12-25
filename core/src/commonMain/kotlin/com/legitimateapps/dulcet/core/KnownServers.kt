package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Who answers at an address without encryption. On another network the same address can be somebody else's machine, so after a change of
 * network, and when the app comes back to the screen, the address says first which server it is; only then a sign-in goes there. Everyone
 * who asks meanwhile waits for that one answer. Connecting asks the same, and counts ([saw]).
 *
 * An https address is never asked, its certificate says who it is, and neither is a server that never told its id. An id can be copied:
 * this keeps a sign-in from a stranger's machine that happens to stand at the address, not from one that pretends.
 */
internal class KnownServers(private val now: () -> Moment = { currentMoment() }) {
    /** Between two changes of network. */
    internal data class Moment(val network: Long, val recheck: Long)

    private class Question(val at: Moment, val answer: Deferred<DomainError?>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private val ids = mutableMapOf<String, String>()
    private val seen = mutableMapOf<Pair<String, String>, Moment>()
    private val open = mutableMapOf<Pair<String, String>, Question>()

    /** Before anything that can take time, for [saw]. */
    fun moment(): Moment = now()

    /** The saved [identity] of the account at [address]: what a password can't say, and a device's own key can. */
    suspend fun know(address: String, identity: String) {
        if (!isPlain(address)) return
        val id = ConnectionEnrollmentStore.lineage(identity)
        lock.withLock { if (id.isBlank()) ids.remove(key(address)) else ids[key(address)] = id }
    }

    /** [address] has just answered as [instanceId], asked at [at]. */
    suspend fun saw(address: String, instanceId: String, at: Moment) {
        if (isPlain(address) && instanceId.isNotBlank()) lock.withLock { seen[key(address) to instanceId] = at }
    }

    /** Null when a sign-in may go to [address]. [instanceId] is the server a device's own key names. */
    suspend fun check(address: String, instanceId: String?, whoAnswers: suspend () -> ServerAnswer): DomainError? {
        if (!isPlain(address)) return null
        while (true) {
            val question = lock.withLock {
                val id = instanceId ?: ids[key(address)] ?: return null
                val server = key(address) to id
                val at = now()
                if (seen[server] == at) return null
                open[server]?.takeIf { it.at == at && !it.answer.isCancelled } ?: Question(at, scope.async { ask(server, at, whoAnswers) })
                    .also { open[server] = it }
            }
            val error = question.answer.await()
            // Said on the network before this one, it says nothing about this one.
            if (question.at == now()) return error
        }
    }

    private suspend fun ask(server: Pair<String, String>, at: Moment, whoAnswers: suspend () -> ServerAnswer): DomainError? {
        val answer = try { whoAnswers() } catch (failure: Exception) { ServerAnswer.Failed(mapAccountConnectionFailure(failure)) }
        val error = when (answer) {
            is ServerAnswer.Named -> if (answer.instanceId == server.second) null else DomainError.Protocol.ServerIdentityChanged
            // A page of some other machine: ours isn't here, which is no reason to believe it was replaced.
            ServerAnswer.Nameless -> DomainError.Transport.Unreachable
            is ServerAnswer.Failed -> answer.error
        }
        lock.withLock {
            if (error == null) seen[server] = at
            if (open[server]?.at == at) open.remove(server)
        }
        return error
    }

    private fun key(address: String) = address.trimEnd('/').lowercase()

    companion object {
        fun isPlain(address: String) = address.startsWith("http://", ignoreCase = true)
        val shared = KnownServers()
        private fun currentMoment() = Moment(ConnectionNetworkEvents.generation(), ConnectionNetworkEvents.recheckGeneration())
    }
}

/** What an address says about itself, asked without a sign-in. */
internal sealed interface ServerAnswer {
    data class Named(val instanceId: String) : ServerAnswer
    /** Something answers there, and it isn't a server that tells its id. */
    data object Nameless : ServerAnswer
    data class Failed(val error: DomainError) : ServerAnswer
}
