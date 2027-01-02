package com.legitimateapps.dulcet.core

import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Who answers at an address without encryption. On another network the same address can be somebody else's machine, so after a change of
 * network, and after a return to the screen where the app can't tell that by itself, the address says first which server it is; only then
 * a sign-in goes there. Everyone who asks meanwhile waits for that one answer. Connecting asks the same, and counts ([saw]).
 *
 * An https address is never asked, its certificate says who it is, and neither is a server that never told its id. An id can be copied:
 * this keeps a sign-in from a stranger's machine that happens to stand at the address, not from one that pretends.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class KnownServers(private val now: () -> Moment = { currentMoment() }) {
    /** Between two changes of network. [name]: the network's own, where the platform has one; 0 is no network, and says nothing about the next. */
    internal data class Moment(val network: Long, val recheck: Long, val name: Long? = null) {
        val counts: Boolean get() = name != 0L
    }

    /** What [check] found out. [askedOn]: the network it is true on, or null where nobody had to ask. */
    internal class Word(val error: DomainError?, val askedOn: Moment?)

    private class Question(val at: Moment, val answer: Deferred<DomainError?>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val lock = Mutex()
    private data class Server(val lineage: String?, val type: String?)
    private val servers = AtomicReference<Map<Pair<String, String>, Server>>(emptyMap())
    private val formServers = AtomicReference<Map<String, Boolean>>(emptyMap())

    fun noteFormPost(address: String, supported: Boolean, remembered: Boolean = false) {
        while (true) {
            val before = formServers.load()
            if (remembered && address in before || before[address] == supported) return
            if (formServers.compareAndSet(before, before + (address to supported))) return
        }
    }

    fun acceptsForms(address: String): Boolean = formServers.load()[address] == true

    private val seen = mutableMapOf<Pair<String, String>, Moment>()
    private val open = mutableMapOf<Pair<String, String>, Question>()

    /** Before anything that can take time, for [saw]. */
    fun moment(): Moment = now()

    /** The saved [identity] of [username] at [address]: what a password can't say, and a device's own key can. */
    fun know(address: String, username: String, identity: String) {
        val account = key(address) to username
        val lineage = ConnectionEnrollmentStore.lineage(identity).takeIf { isPlain(address) && it.isNotBlank() }
        val server = Server(lineage, ServerIdentityPolicy.type(identity))
        while (true) {
            val before = servers.load()
            val after = if (identity.isBlank()) before - account else before + (account to server)
            if (after == before || servers.compareAndSet(before, after)) return
        }
    }

    fun type(address: String, username: String): String? = servers.load()[key(address) to username]?.type

    /** [address] has just answered as [instanceId], asked at [at]. */
    suspend fun saw(address: String, instanceId: String, at: Moment) {
        if (at.counts && isPlain(address) && instanceId.isNotBlank()) lock.withLock { seen[key(address) to instanceId] = at }
    }

    /** Whether the sign-in of [username] may go to [address]. [instanceId] is the server a device's own key names. */
    suspend fun check(address: String, username: String, instanceId: String?, whoAnswers: suspend () -> ServerAnswer): Word {
        if (!isPlain(address)) return Word(null, null)
        val server = key(address) to (instanceId ?: servers.load()[key(address) to username]?.lineage ?: return Word(null, null))
        while (true) {
            val question = lock.withLock {
                val at = now()
                if (at.counts && seen[server] == at) return Word(null, at)
                open[server]?.takeIf { it.at == at && !it.answer.isCancelled } ?: Question(at, scope.async { ask(server, at, whoAnswers) })
                    .also { open[server] = it }
            }
            val error = question.answer.await()
            // Said on the network before this one, it says nothing about this one.
            if (question.at == now()) return Word(error, question.at)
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
            if (error == null && at.counts) seen[server] = at
            if (open[server]?.at == at) open.remove(server)
        }
        return error
    }

    private fun key(address: String) = address.trimEnd('/').lowercase()

    companion object {
        fun isPlain(address: String) = address.startsWith("http://", ignoreCase = true)
        val shared = KnownServers()
        // Where the network itself can be named, coming back to the screen on the same one is no reason to ask again.
        private fun currentMoment(): Moment {
            val name = ConnectionNetworkEvents.whichNetwork.load()
            return if (name?.tellsAll == true) Moment(0, 0, name.now())
            else Moment(ConnectionNetworkEvents.generation(), ConnectionNetworkEvents.recheckGeneration(), name?.now())
        }
    }
}

/** What an address says about itself, asked without a sign-in. */
internal sealed interface ServerAnswer {
    data class Named(val instanceId: String) : ServerAnswer
    /** Something answers there, and it isn't a server that tells its id. */
    data object Nameless : ServerAnswer
    data class Failed(val error: DomainError) : ServerAnswer
}
