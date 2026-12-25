package com.legitimateapps.dulcet.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import io.ktor.http.Url

/**
 * The first sign-in at a new home server, which has no certificate yet. Where nothing speaks HTTPS at a home address that somebody
 * typed, the same address is asked without encryption whether music answers there. No name and no password go along; a person decides
 * whether they do. Never for a saved account: whoever stands in the way of its HTTPS must not get to ask for its password in the open.
 */
internal suspend fun offeringPlainHttp(
    request: AccountConnectionRequest,
    ask: suspend (String) -> PlainAnswer,
    connect: suspend (AccountConnectionRequest) -> AccountConnectionResult,
): AccountConnectionResult {
    val addresses = plainHomeAddresses(request.serverUrl)
    if (addresses.isEmpty() || DeviceKey.isKey(request.password)) return connect(request)
    return coroutineScope {
        val attempt = async { connect(request) }
        // A machine that drops what it doesn't serve leaves HTTPS without an answer for half a minute.
        val early = withTimeoutOrNull(ASKS_AFTER_MILLIS) { attempt.await() }
        if (early != null && !early.nothingSpokeHttps) return@coroutineScope early
        var answer: PlainAnswer = PlainAnswer.None
        for (address in addresses) {
            answer = ask(address)
            if (answer != PlainAnswer.None) break
        }
        val result = early
            ?: (if (answer == PlainAnswer.None) attempt.await() else withTimeoutOrNull(HTTPS_GETS_MILLIS) { attempt.await() })
            ?: AccountConnectionResult.Failed(DomainError.Transport.Unreachable).also { attempt.cancel() }
        if (!result.nothingSpokeHttps) return@coroutineScope result
        when (answer) {
            PlainAnswer.None -> result
            is PlainAnswer.Music -> (result as AccountConnectionResult.Failed).copy(plainHttpAddress = answer.address)
            is PlainAnswer.GoesToHttps -> if (answer.address == addresses.first().replaceFirst("http://", "https://")) result else connect(request.copy(serverUrl = answer.address, allowLocalHttp = false))
        }
    }
}

internal sealed interface PlainAnswer {
    data object None : PlainAnswer
    data class Music(val address: String) : PlainAnswer
    /** The same machine, on the port where it has HTTPS. Another one isn't followed on the word of an open address. */
    data class GoesToHttps(val address: String) : PlainAnswer
}

/** Where a redirect from [asked] leads, if that is HTTPS on the same machine. */
internal fun httpsOnTheSameMachine(asked: String, location: String?): PlainAnswer {
    val from = try { Url(asked) } catch (_: Exception) { return PlainAnswer.None }
    val base = location?.takeIf { it.startsWith("https://", ignoreCase = true) }
        ?.substringBefore('?')?.removeSuffix("/rest/ping.view")?.trimEnd('/') ?: return PlainAnswer.None
    val valid = normalizeServerUrl(base, allowLocalHttp = false) as? NormalizedServerUrl.Valid ?: return PlainAnswer.None
    val address = valid.candidates.single()
    return if (Url(address).host.equals(from.host, ignoreCase = true)) PlainAnswer.GoesToHttps(address) else PlainAnswer.None
}

/** A certificate nobody trusts is an answer: there is HTTPS, and its own message says what to do. */
private val AccountConnectionResult.nothingSpokeHttps: Boolean
    get() = when ((this as? AccountConnectionResult.Failed)?.error) {
        DomainError.Transport.Unreachable, DomainError.Transport.Timeout, DomainError.Security.LocalExceptionViolated -> true
        else -> false
    }

/** Where a typed home address may be asked without encryption: as typed, and without a port also at the one music servers use. */
internal fun plainHomeAddresses(typed: String): List<String> {
    val text = typed.trim()
    val scheme = text.substringBefore("://", "")
    if (scheme.isNotEmpty() && !scheme.equals("http", ignoreCase = true)) return emptyList()
    val base = (normalizeServerUrl(if (scheme.isEmpty()) "http://" + text else text, allowLocalHttp = true) as? NormalizedServerUrl.Valid)
        ?.candidates?.singleOrNull() ?: return emptyList()
    val url = try { Url(base) } catch (_: Exception) { return emptyList() }
    if (!url.host.isHomeAddress()) return emptyList()
    val authority = base.substringAfter("://").substringBefore('/')
    val hasPort = ':' in authority.substringAfterLast(']')
    return if (hasPort) listOf(base) else listOf(base, base.replaceFirst(authority, "$authority:$MUSIC_SERVER_PORT"))
}

/** A full domain name can lead home too, but whoever has one mostly has HTTPS: its silence is worth a look, not a way around. */
private fun String.isHomeAddress(): Boolean {
    val host = removeSurrounding("[", "]").trimEnd('.').lowercase()
    return host.isPermittedLocalHttpAddress() ||
        (':' !in host && host.parseIpv4() == null && ('.' !in host || HOME_ENDINGS.any { host.endsWith(it) }))
}

private val HOME_ENDINGS = listOf(".local", ".lan", ".home", ".home.arpa", ".internal")
private const val MUSIC_SERVER_PORT = 4533
private const val ASKS_AFTER_MILLIS = 1_500L
private const val HTTPS_GETS_MILLIS = 4_500L
